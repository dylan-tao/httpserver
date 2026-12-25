package com.beeico.bixi.internal;

import com.beeico.bixi.api.internal.HeaderEntryTable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * direct coverage for the typed table {@code HeaderMap} stores headers in.
 * the response-head and HPACK-encode paths scan this structure repeatedly via
 * {@link HeaderEntryTable#nextEntry(int)}, so the slot contract and the walk
 * stability across multi-pass assembly are pinned here rather than left to
 * whatever request-level tests happen to exercise.
 */
public class HeaderEntryTableTest {

  /** String pair with an identical hashCode: the classic forced-collision probe */
  static final String COLLIDE_A = "Aa";

  static final String COLLIDE_B = "BB";

  @Test
  public void hashCollisionIsRealNotWishedFor() {
    Assertions.assertEquals(COLLIDE_A.hashCode(), COLLIDE_B.hashCode(), "the collision tests below depend on this pair");
  }

  @Test
  public void zeroCapacityIsUsable() {
    HeaderEntryTable table = new HeaderEntryTable(0);
    Assertions.assertNull(table.put("host", "a.b"));
    Assertions.assertEquals(table.get("host"), "a.b");
    Assertions.assertEquals(table.size(), 1);
    Assertions.assertNull(table.get("missing"));
  }

  @Test
  public void storesAndReturnsRawValues() {
    HeaderEntryTable table = new HeaderEntryTable(8);
    List<String> multi = List.of("text/html", "q=1");
    Assertions.assertNull(table.put("content-type", multi));
    Assertions.assertSame(table.get("content-type"), multi, "the value is stored by reference, not copied or stringified");
    Assertions.assertEquals(table.put("content-type", "text/plain"), multi, "overwrite returns the previous raw value");
    Assertions.assertEquals(table.get("content-type"), "text/plain");
    Assertions.assertEquals(table.size(), 1);
  }

  @Test
  public void tombstoneMidChainKeepsLaterKeysReachable() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put(COLLIDE_A, "1");
    table.put(COLLIDE_B, "2");
    Assertions.assertEquals(table.size(), 2, "both keys sit in one probe chain");
    Assertions.assertEquals(table.put(COLLIDE_A, null), "1");
    Assertions.assertEquals(table.size(), 1);
    Assertions.assertNull(table.get(COLLIDE_A));
    Assertions.assertEquals(table.get(COLLIDE_B), "2", "an empty-value slot must not end the probe for the key behind it");
  }

  @Test
  public void reviveIntoTombstoneDoesNotTruncateTheChain() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put(COLLIDE_A, "1");
    table.put(COLLIDE_B, "2");
    table.put(COLLIDE_A, null);
    Assertions.assertNull(table.put(COLLIDE_A, "3"), "the slot was a tombstone, so nothing was displaced");
    Assertions.assertEquals(table.get(COLLIDE_B), "2");
    Assertions.assertEquals(table.get(COLLIDE_A), "3");
    Assertions.assertEquals(table.size(), 2);
  }

  @Test
  public void removingAnAbsentKeyIsANoOp() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put("accept", "*/*");
    Assertions.assertNull(table.put("if-match", null));
    Assertions.assertEquals(table.size(), 1);
    Assertions.assertEquals(walk(table), List.of("accept=*/*"), "a failed removal must not leave a slot behind");
  }

  /**
   * the resize happens mid-insert at capacity / LOAD_FACTOR_RECIPROCAL, and the
   * copy loop silently drops tombstones - both halves matter for a header table
   * that is written, cleared per request, and written again
   */
  @Test
  public void resizeAcrossTheLoadBoundaryKeepsEveryHeader() {
    HeaderEntryTable table = new HeaderEntryTable(HeaderEntryTable.LOAD_FACTOR_RECIPROCAL);
    int count = 64;
    for (int i = 0; i < count; i++) {
      Assertions.assertNull(table.put("x-flood-" + i, String.valueOf(i)));
    }
    Assertions.assertEquals(table.size(), count);
    for (int i = 0; i < count; i++) {
      Assertions.assertEquals(table.get("x-flood-" + i), String.valueOf(i));
    }
    // tombstone the whole table, then refill: the resize must not carry dead
    // slots forward forever, or used would stay saturated
    for (int i = 0; i < count; i++) {
      table.put("x-flood-" + i, null);
    }
    Assertions.assertEquals(table.size(), 0);
    for (int i = 0; i < count; i++) {
      table.put("x-flood-" + i, "again-" + i);
    }
    Assertions.assertEquals(table.size(), count);
    Assertions.assertEquals(table.get("x-flood-63"), "again-63");
  }

  /** the multi-pass response-head assembly walks slots, not an iterator */
  @Test
  public void slotWalkIsRepeatableWhileUnmutated() {
    HeaderEntryTable table = new HeaderEntryTable(16);
    table.put("date", "now");
    table.put("server", "hs");
    table.put("connection", "keep-alive");
    List<String> first = walk(table);
    Assertions.assertEquals(first.size(), 3);
    Assertions.assertEquals(walk(table), first, "a second pass must see the same slots in the same order");

    table.put("server", null);
    List<String> afterRemove = walk(table);
    Assertions.assertEquals(afterRemove.size(), 2);
    Assertions.assertFalse(afterRemove.contains("server=hs"), "the walk skips empty-value slots");
    int last = -1;
    for (int slot = table.nextEntry(0); slot >= 0; slot = table.nextEntry(slot + 1)) {
      last = slot;
    }
    Assertions.assertEquals(table.nextEntry(last + 1), -1, "the walk terminates after the last live slot");
  }

  @Test
  public void clearMakesEveryKeyInvisible() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    for (int i = 0; i < 3; i++) {
      table.put("k" + i, "v" + i);
    }
    table.clear();
    Assertions.assertEquals(table.size(), 0);
    Assertions.assertEquals(walk(table), List.of());
    Assertions.assertEquals(table.nextEntry(0), -1);
    for (int i = 0; i < 3; i++) {
      Assertions.assertNull(table.get("k" + i));
    }
    Assertions.assertNull(table.put("k0", "reused"), "the freed slots are usable again");
    Assertions.assertEquals(table.size(), 1);
  }

  private static List<String> walk(HeaderEntryTable table) {
    List<String> entries = new ArrayList<>();
    for (int slot = table.nextEntry(0); slot >= 0; slot = table.nextEntry(slot + 1)) {
      entries.add(table.keyAt(slot) + "=" + table.valueAt(slot));
    }
    return entries;
  }

}
