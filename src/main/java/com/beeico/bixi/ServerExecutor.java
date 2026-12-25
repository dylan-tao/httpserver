package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;

/**
 * The default executor, extracted from ServerImpl (the God-class diet):
 * virtual threads by default (JDK 21, JEP 444) — connection handling is
 * blocking-IO-heavy (request reads, drains, SSL handshakes) and
 * thread-per-connection scales far better virtually than on the
 * platform-thread pool. Virtual threads may block on monitors: JDK 24
 * (JEP 491) removed the JEP 444 pinning that made a "no monitors
 * anywhere" rule necessary, and locks that need tryLock (h2 connection,
 * websocket watchdog) keep
 * ReentrantLock for that semantic, not for pinning.
 * opt out with {@code beeico.bixi.dispatch.virtualThreadEnabled=false}
 * <p>
 * The virtual-thread path starts the thread directly instead of going through
 * {@code Executors.newThreadPerTaskExecutor}: that executor keeps every live
 * thread in a {@code ConcurrentHashMap} so {@code shutdownNow()} can interrupt
 * them and {@code awaitTermination()} can wait for them, and neither is part of
 * this server's contract — {@code ServerImpl.stop()} drains by waiting for the
 * in-flight exchange counter, never by interrupting or joining these threads.
 * What stop() does rely on is {@link #execute} rejecting once it observes the
 * shutdown flag (the h2 reader turns that into REFUSED_STREAM,
 * StopDrainsHttp2Test guards the ordering). Note that is a check-then-act
 * guarantee, not a barrier: a submission racing {@link #shutdown()} still
 * starts, exactly as it did through {@code ThreadPerTaskExecutor}. Adding a
 * wait-for-completion or interrupt-all requirement would mean reintroducing the
 * registry, whose cost was ~10% of HTTP/2 CPU in the 8-connection x 32-lane
 * profile.
 */
final class ServerExecutor implements Executor {

  /** set on the virtual-thread path, where no thread bookkeeping is needed */
  private final ThreadFactory virtualFactory;

  /** set on the platform-thread path, which needs the idle-thread reaping */
  private final ExecutorService executor;

  /** shutdown. */
  private volatile boolean shutdown;

  ServerExecutor(final ServerConfig config) {
    if (config.getDispatchVirtualThreadEnabled()) {
      virtualFactory = Thread.ofVirtual().name("beeico-bixi-vt-", 0).factory();
      executor = null;
    } else {
      virtualFactory = null;
      // named and daemon for the same reason the buffered-websocket pool is: the default factory
      // hands out pool-N-thread-M threads that no thread dump identifies, and they are non-daemon
      // while the virtual path's are always daemon, so flipping
      // dispatch.virtualThreadEnabled would silently change whether a blocked handler can keep the
      // JVM alive - a switch between two schedulers must not change the process lifecycle
      executor = Executors.newCachedThreadPool(Thread.ofPlatform().daemon(true).name("beeico-bixi-dispatch-", 0).factory());
    }
  }

  @Override
  public void execute(final Runnable task) {
    if (shutdown) {
      throw new RejectedExecutionException("executor is shut down");
    }
    if (virtualFactory != null) {
      virtualFactory.newThread(task).start();
      return;
    }
    executor.execute(task);
  }

  /** shutdown. */
  public void shutdown() {
    shutdown = true;
    if (executor != null) {
      executor.shutdown();
    }
  }

}
