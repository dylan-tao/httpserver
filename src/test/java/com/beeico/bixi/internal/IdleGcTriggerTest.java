package com.beeico.bixi.internal;

import com.beeico.bixi.api.IdleReclaimReport;
import org.junit.jupiter.api.Assertions;
import org.opentest4j.TestAbortedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * the heap step is the only part of the idle pass that touches the whole JVM, so its
 * guardrails are the contract here: an unconfigured budget must not ask for a collection
 * even with the gate wide open (and must not burn the give-up latch, which is
 * process-wide), the number in the report is heap-committed rather than whatever
 * totalMemory happens to mean on the running collector, nothing gets reported for a pause
 * the caller did not agree to, and a heap that has not grown since the last collection is
 * not offered one.
 */
public class IdleGcTriggerTest {

  /** dead megabytes stranded on the heap: comfortably over the pass's own 64MB floor */
  private static final int GATE_MILLIONS = 100;

  /** the configured default, restated here so a change to it is a deliberate edit in both files */
  private static final long FLOOR_BYTES = 64L << 20;

  /** bytes held reachable for the body of a test, so a collection has nothing to return */
  private final List<byte[]> live = new ArrayList<>();

  @BeforeEach
  void resetLatch() {
    IdleGcTrigger.resetForTests();
  }

  @AfterEach
  void resetLatchWhenDone() {
    live.clear();
    IdleGcTrigger.resetForTests();
  }

  /** the budget guard has to hold with the gate open too, or it proves nothing about the budget */
  @Test
  public void anUnconfiguredBudgetAsksForNothing() {
    strand();
    Assertions.assertTrue(IdleGcTrigger.worthIt(IdleGcTrigger.heapCommitted(), FLOOR_BYTES),
        "dead committed capacity did not open the gate on this JVM");
    GarbageCollectorMXBean oldGen = IdleGcTrigger.g1OldGen();
    long collections = oldGen == null ? -1 : oldGen.getCollectionCount();
    Assertions.assertNull(IdleGcTrigger.reclaim(0, FLOOR_BYTES), "budget 0 must not collect");
    Assertions.assertNull(IdleGcTrigger.reclaim(-1, FLOOR_BYTES), "a negative budget must not collect");
    if (oldGen != null) {
      Assertions.assertEquals(oldGen.getCollectionCount(), collections, "an off switch asked the JVM to collect anyway");
    }
    Assertions.assertFalse(IdleGcTrigger.isDisabled(),
        "declining because the feature is off says nothing about this JVM: it must not disable it for the process");
  }

  /** the collector decision has to match the bean list, whatever collector the run uses */
  @Test
  public void onlyG1IsDriven() {
    boolean anyG1 = false;
    for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      anyG1 |= bean.getName().startsWith("G1");
    }
    GarbageCollectorMXBean oldGen = IdleGcTrigger.g1OldGen();
    if (anyG1) {
      Assertions.assertNotNull(oldGen,
          "G1 is running but no old-generation bean was found: the pass would give up for nothing");
      Assertions.assertTrue(oldGen.getName().contains("Old"),
          "the pause is measured on the collector a full collection reports to: " + oldGen.getName());
    } else {
      Assertions.assertNull(oldGen, "ZGC and Shenandoah uncommit on their own, Serial and Parallel never return memory");
    }
  }

  /** a report that counted metaspace or code cache would overstate what was handed back */
  @Test
  public void committedCountsHeapPoolsOnly() {
    long heap = 0;
    long everything = 0;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      everything += pool.getUsage().getCommitted();
      if (pool.getType() == MemoryType.HEAP) {
        heap += pool.getUsage().getCommitted();
      }
    }
    Assertions.assertEquals(IdleGcTrigger.heapCommitted(), heap, "the pass must read the same sum the report claims");
    Assertions.assertTrue(everything > heap, "no non-heap pools are visible on this run, so the guard is untested");
  }

  /** an open gate plus a budget the pause fits inside is the only case that reports a heap */
  @Test
  public void anOpenGateReportsCommittedAndPause() {
    strand();
    Assertions.assertTrue(IdleGcTrigger.worthIt(IdleGcTrigger.heapCommitted(), FLOOR_BYTES),
        "the gate stayed shut, so the reporting branch is untested");
    IdleReclaimReport.Heap heap = IdleGcTrigger.reclaim(60_000, FLOOR_BYTES);
    if (heap == null) {
      Assertions.assertTrue(IdleGcTrigger.isDisabled(), "an open gate that declines must be a JVM this feature cannot serve");
      return;
    }
    Assertions.assertTrue(heap.pauseMillis() >= 0);
    Assertions.assertTrue(heap.committedBeforeMb() >= heap.committedAfterMb(),
        "a collection cannot commit more heap than it started with: " + heap);
    Assertions.assertTrue(heap.returnedMb() >= 0);
    Assertions.assertFalse(IdleGcTrigger.isDisabled(), "an in-budget collection must not disable the behaviour");
  }

  /**
   * the case a floor cannot cover on its own: a heap that is mostly live data comes back
   * from a collection at about the size it went in, so only the record of what the last
   * pass settled keeps the next idle entry from paying for that pause again
   */
  @Test
  public void aHeapThatStayedPutIsNotOfferedAnotherPause() {
    for (int i = 0; i < GATE_MILLIONS; i++) {
      byte[] chunk = new byte[1 << 20];
      Arrays.fill(chunk, (byte) i);
      live.add(chunk);
    }
    Assertions.assertEquals(live.size(), GATE_MILLIONS, "live chunks held");
    IdleReclaimReport.Heap heap = IdleGcTrigger.reclaim(60_000, FLOOR_BYTES);
    if (heap == null) {
      Assertions.assertTrue(IdleGcTrigger.isDisabled(), "an open gate that declines must be a JVM this feature cannot serve");
      return;
    }
    Assertions.assertFalse(IdleGcTrigger.worthIt(IdleGcTrigger.heapCommitted(), FLOOR_BYTES),
        "a heap that was just collected and is still mostly live is worth collecting again: " + heap);
    GarbageCollectorMXBean oldGen = IdleGcTrigger.g1OldGen();
    long collections = oldGen == null ? -1 : oldGen.getCollectionCount();
    Assertions.assertNull(IdleGcTrigger.reclaim(60_000, FLOOR_BYTES), "the pass asked again about a heap it had just settled");
    if (oldGen != null) {
      Assertions.assertEquals(oldGen.getCollectionCount(), collections, "a settled heap was collected a second time");
    }
  }

  /**
   * what a pass may report and what it may keep asking for are one fact: either the pause
   * stayed inside the budget and is reported, or it overran and the give-up is
   * process-wide. a one-millisecond budget is the smallest real ask, so whichever way this
   * JVM answers it, the pairing has to hold.
   */
  @Test
  public void onlyAnInBudgetPauseIsReportable() {
    strand();
    GarbageCollectorMXBean oldGen = IdleGcTrigger.g1OldGen();
    long collections = oldGen == null ? -1 : oldGen.getCollectionCount();
    IdleReclaimReport.Heap heap = IdleGcTrigger.reclaim(1, FLOOR_BYTES);
    if (heap != null) {
      Assertions.assertTrue(heap.pauseMillis() <= 1,
          "a pause over the budget was reported as if it had been paid for: " + heap);
      Assertions.assertFalse(IdleGcTrigger.isDisabled());
      return;
    }
    if (oldGen != null && oldGen.getCollectionCount() != collections) {
      Assertions.assertTrue(IdleGcTrigger.isDisabled(),
          "a collection that happened and goes unreported must have cost the process the feature");
    }
  }

  /**
   * the growth floor belongs to the caller now, and both of its edges are checkable without
   * a JVM that cooperates: a floor above everything committed has to decline on arithmetic and
   * then decline in the method too, without spending the process-wide give-up on a pause the
   * caller never priced
   */
  @Test
  public void theFloorIsTheCallersToMove() {
    strand();
    long committed = IdleGcTrigger.heapCommitted();
    Assertions.assertTrue(IdleGcTrigger.worthIt(committed, 0), "a zero floor refused the heap it was handed");
    Assertions.assertTrue(IdleGcTrigger.worthIt(committed, FLOOR_BYTES),
        "the default floor stayed shut on " + (committed >> 20) + "MB of stranded dead committed heap");
    Assertions.assertFalse(IdleGcTrigger.worthIt(committed, committed + (512L << 20)),
        "a floor past every committed byte on hand still opened the gate");
    GarbageCollectorMXBean oldGen = IdleGcTrigger.g1OldGen();
    long collections = oldGen == null ? -1 : oldGen.getCollectionCount();
    Assertions.assertNull(IdleGcTrigger.reclaim(60_000, committed + (512L << 20)),
        "an unreachable floor still paid for a collection");
    if (oldGen != null) {
      Assertions.assertEquals(oldGen.getCollectionCount(), collections, "an unreachable floor asked the JVM to collect anyway");
    }
    Assertions.assertFalse(IdleGcTrigger.isDisabled(),
        "declining because the caller priced the ask too high says nothing about this JVM: it must not disable it for the process");
  }

  /**
   * grow committed and leave the bytes dead: the shape a server is in once its traffic
   * stops. a young collection turns dead ballast into free capacity and is the one
   * collection that does not uncommit, so committed stays where it grew to
   */
  private void strand() {
    if (Runtime.getRuntime().maxMemory() < 256L << 20) {
      throw new TestAbortedException("the test JVM heap cannot be grown past the pass's 64MB floor on purpose");
    }
    List<byte[]> chunks = new ArrayList<>();
    for (int i = 0; i < GATE_MILLIONS; i++) {
      byte[] chunk = new byte[1 << 20];
      Arrays.fill(chunk, (byte) i);
      chunks.add(chunk);
    }
    Assertions.assertEquals(chunks.size(), GATE_MILLIONS, "heap pressure chunks allocated");
    chunks.clear();
    for (int i = 0; i < 64; i++) {
      byte[] shortLived = new byte[4 << 20];
      shortLived[0] = (byte) i;
      shortLived[1] = shortLived[0];
    }
  }

}
