package com.beeico.bixi.api;

/**
 * the outcome of one deep-idle reclaim pass, delivered to
 * {@link ServerListener#idleReclaimed(IdleReclaimReport)}. Every number is what
 * the pass actually released, not a configured limit, so a listener can tell a
 * server that had nothing to reclaim from one that silently did nothing.
 * @param quietMillis how long the server had been idle when the pass ran
 * @param connectionsQuiet connections still open while the pass ran, none of
 *          them parsing or handling a request
 * @param cachesCleared memo entries dropped from process-wide case caches
 * @param handlersSwept registered handlers implementing {@link Reclaimable}
 * @param handlerResources resources those handlers reported releasing
 * @param heap the result of the heap-shrinking collection the pass asked for, or
 *          null when it was skipped: budget off, already given up, not G1, or the
 *          committed heap had not grown since the pass last settled it
 */
public record IdleReclaimReport(long quietMillis, int connectionsQuiet, int cachesCleared, int handlersSwept,
    int handlerResources, Heap heap) {

  /**
   * one explicit collection, reported in the units the pass measured it in
   * @param committedBeforeMb heap committed before the collection
   * @param committedAfterMb heap committed after it, i.e. what stayed mapped
   * @param pauseMillis wall time the collection cost the process
   */
  public record Heap(long committedBeforeMb, long committedAfterMb, long pauseMillis) {

    /**
     * heap this collection handed back to the OS
     * @return megabytes returned to the operating system
     */
    public long returnedMb() {
      return committedBeforeMb - committedAfterMb;
    }

  }

  /**
   * a pass that ran and found nothing to release
   * @param quietMillis how long the server had been idle
   * @return a report with every released amount set to zero
   */
  public static IdleReclaimReport empty(final long quietMillis) {
    return new IdleReclaimReport(quietMillis, 0, 0, 0, 0, null);
  }

}
