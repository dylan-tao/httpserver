package com.beeico.bixi;

import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.IdleReclaimReport;
import com.beeico.bixi.api.Reclaimable;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.http2.hpack.HeaderField;
import com.beeico.bixi.internal.IdleGcTrigger;

import java.util.TimerTask;

/**
 * The one-shot deep-idle pass, scheduled when a server's traffic stops and gone
 * once it fires. The connection cleaner already handles the seconds scale: it
 * idle-closes, shrinks h2 buffers and caps the idle pool on every keep-alive.
 * What it cannot do is touch state that outlives the connections - the shared
 * hpack case memos, or a handler's own idle pool - because those are keyed by
 * name and target, not by a connection that eventually closes.
 * <p>The pass runs at most once per idle entry as a one-shot {@code TimerTask}
 * on the cleaner timer (never periodic), so a server that stays dormant for a
 * week does nothing after that single pass. Everything
 * it releases is a cache with a rebuild path: a folded header name costs one
 * concat, a swept pooled socket was already past its TTL. Nothing here closes a
 * live connection or disturbs an in-flight exchange.
 * <p>Turning that released memory back to the operating system is on by default
 * and can be disabled with {@code idleReclaim.gcEnabled=false}, because it costs
 * the process a safepoint: {@link IdleGcTrigger}
 * is reached only when {@code idleReclaim.gcEnabled} is true. It runs last so the
 * collection can see everything this pass made unreachable, and quiescence is
 * re-checked at that point rather than carried over from the entry gate.
 */
class IdleReclaimTask extends TimerTask {

  /** server. */
  private final ServerImpl server;

  IdleReclaimTask(final ServerImpl server) {
    super();
    this.server = server;
  }

  /**
   * isolation for the shared java.util.Timer thread: its loop absorbs only
   * InterruptedException, so any throwable escaping the pass would silently
   * cancel every timer task this server still depends on - idle closing,
   * request timeouts, the idle cap - for the rest of the process
   */
  @Override
  public void run() {
    boolean ran = false;
    try {
      ran = pass();
    } catch (Throwable t) {
      server.logger().log(java.lang.System.Logger.Level.WARNING, () -> "idle reclaim pass failed: " + t);
    } finally {
      // a pass that did not run to completion - skipped at its own gate, or
      // aborted by a throwable - did no work, so hand the one-shot latch back
      // for the quiescence observers to re-arm. a pass that completed keeps it
      // set: one pass per idle entry is the contract
      if (!ran) {
        server.idlePassAbandoned(this);
      }
    }
  }

  /*
   * every condition is re-read at fire time. the request path cancels this task
   * when traffic resumes, but a request can also land between the cancel check
   * and the timer delivering the task, so the quiet clock and the busy registry
   * are both verified here rather than trusted from the arming side
   */
  /** {@return true if the pass ran to completion, false if it was skipped at its gate} */
  private boolean pass() {
    final long quiet = server.quietMillis();
    if (quiet < server.idleReclaimQuietMillis() || !server.fullyIdle()) {
      return false;
    }
    final int cachesCleared = HeaderField.clearCaseCaches();
    int handlersSwept = 0;
    int handlerResources = 0;
    for (final HttpHandler handler : server.registeredHandlers()) {
      if (!(handler instanceof Reclaimable reclaimable)) {
        continue;
      }
      handlersSwept++;
      try {
        handlerResources += reclaimable.reclaimIdle(server.config());
      } catch (Throwable t) {
        // one broken handler must not silently skip the listeners: the pass
        // reports what it did manage to reclaim
        server.logger().log(java.lang.System.Logger.Level.WARNING, () -> "reclaimIdle failed for " + handler + ": " + t);
      }
    }
    IdleReclaimReport.Heap heap = null;
    // the idle gate at the top of this pass cannot be trusted down here: clearing the
    // memos and sweeping every Reclaimable handler costs time, and a request that lands
    // inside that window would be paused by a collection whose whole premise is that the
    // server has stopped working
    if (server.config().getIdleReclaimGcEnabled() && server.fullyIdle()) {
      final long gcPauseMillis = server.config().getIdleReclaimGcPauseDuration();
      // minReturnSize is a Size key, so it already arrives in bytes: the figure an operator
      // writes as 64mb and the committed-heap growth this compares against are the same unit
      heap = IdleGcTrigger.reclaim(gcPauseMillis, server.config().getIdleReclaimMinReturnSize());
    }
    final IdleReclaimReport report =
        new IdleReclaimReport(quiet, server.allConnections().size(), cachesCleared, handlersSwept, handlerResources, heap);
    final ServerListener listener = server.listener();
    if (listener != null) {
      try {
        listener.idleReclaimed(report);
      } catch (Throwable t) {
        server.logger().log(java.lang.System.Logger.Level.WARNING, () -> "idleReclaimed listener failed: " + t);
      }
    }
    return true;
  }

}
