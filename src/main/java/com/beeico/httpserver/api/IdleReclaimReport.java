package com.beeico.httpserver.api;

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
 */
public record IdleReclaimReport(long quietMillis, int connectionsQuiet, int cachesCleared, int handlersSwept,
    int handlerResources) {

  /** a pass that ran and found nothing to release */
  public static IdleReclaimReport empty(long quietMillis) {
    return new IdleReclaimReport(quietMillis, 0, 0, 0, 0);
  }

}
