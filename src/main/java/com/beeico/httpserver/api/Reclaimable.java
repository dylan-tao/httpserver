package com.beeico.httpserver.api;

/**
 * Optional interface for a handler that keeps resources alive past the end of a
 * request - pooled upstream sockets, memo tables, scratch buffers - and can drop
 * them once traffic stops. A server's idle pass calls {@link #reclaimIdle()} on
 * every registered handler that implements this, which is the only moment such
 * a handler gets to act on quiet: an entry that stops receiving traffic never
 * reaches the code path that would have expired it.
 * <p>
 * Implementations must be safe to call concurrently and repeatedly, must not
 * disturb in-flight work, and must not require a following call to rebuild state
 * - whatever is released is expected to be re-created on demand.
 */
@FunctionalInterface
public interface Reclaimable {

  /**
   * release resources held only because traffic once existed
   * @return how many were released, for {@link IdleReclaimReport}
   */
  int reclaimIdle();

}
