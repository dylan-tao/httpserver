package com.beeico.bixi.internal;

import com.beeico.bixi.api.internal.OpenAddressingTable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * direct coverage for the flat-array map behind HeaderMap, the HPACK context
 * and the header field lists: the slot-state contract (empty / live /
 * tombstone) is what the remove-then-re-add and resize paths depend on, and
 * none of it is reachable from the request-facing tests once the table
 * degenerates.
 */
public class OpenAddressingTableTest {

  /**
   * keys that all hash identically: forces linear probing and tombstone reuse
   */
  record Colliding(String name) {

    @Override
    public int hashCode() {
      return 42;
    }

    @Override
    public boolean equals(Object obj) {
      return obj instanceof Colliding(String name1) && name1.equals(name);
    }

    @Override
    public String toString() {
      return name;
    }

  }

  /** the capacity floor: ExactHeaderNameSet.of() builds a zero-capacity map */
  @Test
  public void zeroCapacityIsUsable() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(0);
    Assertions.assertNull(map.put("a", "1"));
    Assertions.assertEquals(map.get("a"), "1");
    Assertions.assertEquals(map.size(), 1);
    Assertions.assertNull(map.get("missing"));
  }

  @Test
  public void negativeCapacityIsUsable() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(-8);
    map.put("k", "v");
    Assertions.assertEquals(map.get("k"), "v");
  }

  /**
   * the tombstone revival accounting: a put-null leaves the slot occupied but
   * dead, and re-adding through that slot must count the entry again (a
   * regression here left size() at 0 while the key was live)
   */
  @Test
  public void removeThenReAddKeepsSizeHonest() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(8);
    Assertions.assertNull(map.put("a", "1"));
    Assertions.assertEquals(map.size(), 1);
    Assertions.assertEquals(map.put("a", null), "1", "put-null returns the removed value");
    Assertions.assertEquals(map.size(), 0);
    Assertions.assertNull(map.get("a"));
    Assertions.assertNull(map.put("a", "2"), "the slot was a tombstone, not a live entry");
    Assertions.assertEquals(map.size(), 1);
    Assertions.assertEquals(map.get("a"), "2");
  }

  @Test
  public void removingAnAbsentKeyCreatesNoEntry() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(4);
    Assertions.assertNull(map.put("ghost", null));
    Assertions.assertEquals(map.size(), 0);
    Assertions.assertFalse(map.keys().iterator().hasNext(), "a removal probe must not leave an empty-value slot behind");
  }

  @Test
  public void overwriteReturnsOldValue() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(4);
    map.put("a", "1");
    Assertions.assertEquals(map.put("a", "2"), "1");
    Assertions.assertEquals(map.size(), 1);
    Assertions.assertEquals(map.get("a"), "2");
  }

  /**
   * every key hashes to the same slot: probes must chain, and a removal in
   * the middle of the chain must not terminate a later key's lookup
   */
  @Test
  public void collisionsStayReachableAcrossTombstones() {
    OpenAddressingTable<Colliding, String> map = new OpenAddressingTable<>(4);
    for (int i = 0; i < 6; i++) {
      map.put(new Colliding("k" + i), "v" + i);
    }
    Assertions.assertEquals(map.size(), 6);
    map.put(new Colliding("k2"), null);
    map.put(new Colliding("k4"), null);
    Assertions.assertEquals(map.size(), 4);
    for (int i = 0; i < 6; i++) {
      Colliding key = new Colliding("k" + i);
      Assertions.assertEquals(map.get(key), i == 2 || i == 4 ? null : "v" + i, "probed entry " + i);
    }
    // reviving into a tombstoned slot keeps the chain walkable
    map.put(new Colliding("k2"), "again");
    Assertions.assertEquals(map.get(new Colliding("k5")), "v5", "re-adding must not truncate the collision chain");
    Assertions.assertEquals(map.size(), 5);
  }

  @Test
  public void resizeKeepsEveryEntry() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(4);
    List<String> keys = new ArrayList<>();
    for (int i = 0; i < 200; i++) {
      String key = "key-" + i;
      keys.add(key);
      map.put(key, "value-" + i);
    }
    Assertions.assertEquals(map.size(), 200);
    for (int i = 0; i < 200; i++) {
      Assertions.assertEquals(map.get(keys.get(i)), "value-" + i);
    }
    // tombstone-heavy: drop everything, then refill - the resize path must
    // discard tombstones instead of carrying them forever
    for (String key : keys) {
      map.put(key, null);
    }
    Assertions.assertEquals(map.size(), 0);
    for (int i = 0; i < 200; i++) {
      map.put(keys.get(i), "second-" + i);
    }
    Assertions.assertEquals(map.size(), 200);
    Assertions.assertEquals(map.get("key-7"), "second-7");
  }

  @Test
  public void indexedWalkSkipsTombstones() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(16);
    map.put("a", "1");
    map.put("b", "2");
    map.put("c", "3");
    map.put("b", null);
    List<String> walked = new ArrayList<>();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      walked.add(map.keyAt(slot) + "=" + map.valueAt(slot));
    }
    Assertions.assertEquals(walked.size(), 2, "live entries only: " + walked);
    Assertions.assertTrue(walked.contains("a=1") && walked.contains("c=3"));
    Assertions.assertEquals(map.nextEntry(0), map.nextEntry(0), "slot walk is repeatable while unmutated");
  }

  @Test
  public void keysIterableCoversLiveEntriesAndTerminates() {
    OpenAddressingTable<Colliding, String> map = new OpenAddressingTable<>(4);
    map.put(new Colliding("x"), "1");
    map.put(new Colliding("y"), "2");
    map.put(new Colliding("z"), null);
    Set<String> names = new HashSet<>();
    for (Colliding key : map.keys()) {
      names.add(key.name);
    }
    Assertions.assertEquals(names, Set.of("x", "y"));
    Iterator<Colliding> it = map.keys().iterator();
    while (it.hasNext()) {
      it.next();
    }
    Assertions.assertThrows(NoSuchElementException.class, it::next);
  }

  @Test
  public void clearEmptiesBothArrays() {
    // a stale non-null key in a cleared table would occupy probe slots and
    // break the empty-slot termination used by get()
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(4);
    for (int i = 0; i < 5; i++) {
      map.put("k" + i, "v" + i);
    }
    map.clear();
    Assertions.assertEquals(map.size(), 0);
    Assertions.assertFalse(map.keys().iterator().hasNext());
    for (int i = 0; i < 5; i++) {
      Assertions.assertNull(map.get("k" + i));
    }
    map.put("fresh", "1");
    Assertions.assertEquals(map.get("fresh"), "1");
    Assertions.assertEquals(map.size(), 1);
  }

  /** get() probes identity first, then equality: an equal instance must hit */
  @Test
  public void lookupMatchesOnEqualityNotIdentity() {
    OpenAddressingTable<String, String> map = new OpenAddressingTable<>(8);
    String stored = "content-length";
    map.put(stored, "12");
    Assertions.assertEquals(map.get(new String(stored.toCharArray())), "12");
  }

}
