package com.beeico.bixi.internal;

import com.beeico.bixi.api.IdleReclaimReport;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one way a server library can hand committed heap back out of the running process:
 * ask for a single collection at the end of a deep-idle window, then use java.management -
 * part of every JDK image, unlike jdk.management - to prove what it cost and what it
 * returned.
 * <p>Asking is a blunt instrument and this class treats it as one. An explicit
 * collection sweeps the whole JVM, including the host application's objects, and its
 * duration tracks the LIVE set rather than the committed size - a few milliseconds for
 * a server that holds 10MB, unbounded for one that holds gigabytes. Three things contain
 * that: the caller has to name a pause budget (the feature is off otherwise) and the
 * growth it expects to buy back (64MB by default, which is a figure no smaller heap can
 * reach and no larger heap should settle for), the committed heap has to have grown past
 * that since this pass last collected, and the first outcome that either overran the
 * budget or did not happen at all disables the behaviour for the process. A deployment
 * that neutralises explicit collections (-XX:+DisableExplicitGC) is
 * detected by the same measurement rather than by reading a flag it would take
 * jdk.management to see.
 * <p>Only G1 is driven: ZGC and Shenandoah uncommit on their own (ZUncommit is on by
 * default), and Serial or Parallel never return committed memory, so a collection there
 * would buy a pause and nothing else.
 */
public final class IdleGcTrigger {

  /**
   * committed heap left standing after the last collection this pass asked for. A server
   * has to grow it by the caller's minimum before another pause is worth paying, which is
   * what stops a settled heap from being collected on every idle entry. A process starts at
   * zero: nothing measured yet, so nothing earned.
   */
  private static final AtomicLong SETTLED_COMMITTED = new AtomicLong();

  /**
   * process-wide on purpose. both reasons to give up - explicit collections being
   * swallowed, and the live set being too large for the budget - are properties of the
   * JVM, so one server's measurement is the right answer for every other server in it
   */
  private static final AtomicBoolean DISABLED = new AtomicBoolean();

  private IdleGcTrigger() {}

  /**
   * @param pauseBudgetMillis the ceiling the caller will pay for the collection;
   *          anything but a positive value skips it entirely
   * @param minReturnBytes committed growth that has to be at stake to ask at all; a floor this
   *          JVM cannot reach keeps the step from ever firing, one it clears by a hair turns
   *          the pause into a rounding error
   * @return what the collection did, or null when nothing was attempted
   */
  public static IdleReclaimReport.Heap reclaim(final long pauseBudgetMillis, final long minReturnBytes) {
    final long committedBefore = heapCommitted();
    if (pauseBudgetMillis <= 0 || DISABLED.get() || !worthIt(committedBefore, minReturnBytes)) {
      return null;
    }
    final GarbageCollectorMXBean oldGen = g1OldGen();
    if (oldGen == null) {
      DISABLED.set(true);
      return null;
    }
    final long collectionsBefore = oldGen.getCollectionCount();
    final long started = System.nanoTime();
    ask();
    final long pauseMillis = (System.nanoTime() - started) / 1_000_000L;
    if (oldGen.getCollectionCount() == collectionsBefore) {
      // the request was swallowed (-XX:+DisableExplicitGC, or a VM that ignores it):
      // repeating it on every idle entry would only ever cost the safepoint handshake
      DISABLED.set(true);
      return null;
    }
    final long committedAfter = heapCommitted();
    SETTLED_COMMITTED.set(committedAfter);
    if (pauseMillis > pauseBudgetMillis) {
      DISABLED.set(true);
      return null;
    }
    return new IdleReclaimReport.Heap(committedBefore >> 20, committedAfter >> 20, pauseMillis);
  }

  /**
   * the request itself, in one place so the only call site is obvious to whoever reads
   * a production pause back to this line. the project-wide rule against explicit
   * collections stays on for every other line in the library, which is the point
   */
  private static void ask() {
    System.gc();
  }

  /**
   * is there committed growth for a collection to work on. No witness of "bytes a
   * collection could return" exists without collecting: freeMemory() counts uncollected
   * young garbage as used, and old-generation usage counts uncollected promoted garbage as
   * live, so both read as "nothing at stake" on the exact server this pass exists for - one
   * whose traffic stopped, which is also what stopped its collections. Growth past the last
   * collection is the quantity that is true at the time the pass runs.
   */
  static boolean worthIt(final long committedBytes, final long minReturnableBytes) {
    return committedBytes >= SETTLED_COMMITTED.get() + minReturnableBytes;
  }

  /** the G1 old-generation collector, or null when this JVM is not running G1 */
  static GarbageCollectorMXBean g1OldGen() {
    GarbageCollectorMXBean old = null;
    boolean g1 = false;
    for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      final String name = bean.getName();
      g1 |= name.startsWith("G1");
      if (name.contains("Old")) {
        old = bean;
      }
    }
    return g1 ? old : null;
  }

  /**
   * heap committed, summed over the pool beans. Runtime.totalMemory() is NOT this under
   * every collector, and the pool sum is the number that actually moved in the
   * measurements
   */
  static long heapCommitted() {
    long sum = 0;
    for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() == MemoryType.HEAP) {
        // getUsage() is documented nullable for pools without a committed
        // usage MXBean: skipping one pool must not abort the whole measurement
        final MemoryUsage usage = pool.getUsage();
        if (usage != null) {
          sum += usage.getCommitted();
        }
      }
    }
    return sum;
  }

  /** test seam: the give-up latch, the one piece of judgement this class keeps */
  static boolean isDisabled() {
    return DISABLED.get();
  }

  /** test seam */
  static void resetForTests() {
    DISABLED.set(false);
    SETTLED_COMMITTED.set(0);
  }

}
