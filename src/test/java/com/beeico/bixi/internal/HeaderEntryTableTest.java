package com.beeico.bixi.internal;

import com.beeico.bixi.api.internal.HeaderEntryTable;

import org.testng.Assert;
import org.testng.annotations.Test;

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
    Assert.assertEquals(COLLIDE_A.hashCode(), COLLIDE_B.hashCode(), "the collision tests below depend on this pair");
  }

  @Test
  public void zeroCapacityIsUsable() {
    HeaderEntryTable table = new HeaderEntryTable(0);
    Assert.assertNull(table.put("host", "a.b"));
    Assert.assertEquals(table.get("host"), "a.b");
    Assert.assertEquals(table.size(), 1);
    Assert.assertNull(table.get("missing"));
  }

  @Test
  public void storesAndReturnsRawValues() {
    HeaderEntryTable table = new HeaderEntryTable(8);
    List<String> multi = List.of("text/html", "q=1");
    Assert.assertNull(table.put("content-type", multi));
    Assert.assertSame(table.get("content-type"), multi, "the value is stored by reference, not copied or stringified");
    Assert.assertEquals(table.put("content-type", "text/plain"), multi, "overwrite returns the previous raw value");
    Assert.assertEquals(table.get("content-type"), "text/plain");
    Assert.assertEquals(table.size(), 1);
  }

  @Test
  public void tombstoneMidChainKeepsLaterKeysReachable() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put(COLLIDE_A, "1");
    table.put(COLLIDE_B, "2");
    Assert.assertEquals(table.size(), 2, "both keys sit in one probe chain");
    Assert.assertEquals(table.put(COLLIDE_A, null), "1");
    Assert.assertEquals(table.size(), 1);
    Assert.assertNull(table.get(COLLIDE_A));
    Assert.assertEquals(table.get(COLLIDE_B), "2", "an empty-value slot must not end the probe for the key behind it");
  }

  @Test
  public void reviveIntoTombstoneDoesNotTruncateTheChain() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put(COLLIDE_A, "1");
    table.put(COLLIDE_B, "2");
    table.put(COLLIDE_A, null);
    Assert.assertNull(table.put(COLLIDE_A, "3"), "the slot was a tombstone, so nothing was displaced");
    Assert.assertEquals(table.get(COLLIDE_B), "2");
    Assert.assertEquals(table.get(COLLIDE_A), "3");
    Assert.assertEquals(table.size(), 2);
  }

  @Test
  public void removingAnAbsentKeyIsANoOp() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    table.put("accept", "*/*");
    Assert.assertNull(table.put("if-match", null));
    Assert.assertEquals(table.size(), 1);
    Assert.assertEquals(walk(table), List.of("accept=*/*"), "a failed removal must not leave a slot behind");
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
      Assert.assertNull(table.put("x-flood-" + i, String.valueOf(i)));
    }
    Assert.assertEquals(table.size(), count);
    for (int i = 0; i < count; i++) {
      Assert.assertEquals(table.get("x-flood-" + i), String.valueOf(i));
    }
    // tombstone the whole table, then refill: the resize must not carry dead
    // slots forward forever, or used would stay saturated
    for (int i = 0; i < count; i++) {
      table.put("x-flood-" + i, null);
    }
    Assert.assertEquals(table.size(), 0);
    for (int i = 0; i < count; i++) {
      table.put("x-flood-" + i, "again-" + i);
    }
    Assert.assertEquals(table.size(), count);
    Assert.assertEquals(table.get("x-flood-63"), "again-63");
  }

  /** the multi-pass response-head assembly walks slots, not an iterator */
  @Test
  public void slotWalkIsRepeatableWhileUnmutated() {
    HeaderEntryTable table = new HeaderEntryTable(16);
    table.put("date", "now");
    table.put("server", "hs");
    table.put("connection", "keep-alive");
    List<String> first = walk(table);
    Assert.assertEquals(first.size(), 3);
    Assert.assertEquals(walk(table), first, "a second pass must see the same slots in the same order");

    table.put("server", null);
    List<String> afterRemove = walk(table);
    Assert.assertEquals(afterRemove.size(), 2);
    Assert.assertFalse(afterRemove.contains("server=hs"), "the walk skips empty-value slots");
    int last = -1;
    for (int slot = table.nextEntry(0); slot >= 0; slot = table.nextEntry(slot + 1)) {
      last = slot;
    }
    Assert.assertEquals(table.nextEntry(last + 1), -1, "the walk terminates after the last live slot");
  }

  @Test
  public void clearMakesEveryKeyInvisible() {
    HeaderEntryTable table = new HeaderEntryTable(4);
    for (int i = 0; i < 3; i++) {
      table.put("k" + i, "v" + i);
    }
    table.clear();
    Assert.assertEquals(table.size(), 0);
    Assert.assertEquals(walk(table), List.of());
    Assert.assertEquals(table.nextEntry(0), -1);
    for (int i = 0; i < 3; i++) {
      Assert.assertNull(table.get("k" + i));
    }
    Assert.assertNull(table.put("k0", "reused"), "the freed slots are usable again");
    Assert.assertEquals(table.size(), 1);
  }

  private static List<String> walk(HeaderEntryTable table) {
    List<String> entries = new ArrayList<>();
    for (int slot = table.nextEntry(0); slot >= 0; slot = table.nextEntry(slot + 1)) {
      entries.add(table.keyAt(slot) + "=" + table.valueAt(slot));
    }
    return entries;
  }

}
