package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerOptions;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The connection cleaner, the idle-reclaim pass and the h2 keepalive ping all
 * ride one shared {@link java.util.Timer} per server. Timer's own loop absorbs
 * only InterruptedException: a Throwable escaping a single pass would silently
 * stop that thread and take the server's idle closing, request timeouts and
 * keepalive with it for the rest of the process. Each task therefore wraps its
 * pass in catch(Throwable). These tests prove the guard by making a task's
 * collaborator throw a controlled Error, then scheduling a canary behind it on
 * the same timer - if the guard were gone, the Error would kill the thread and
 * the canary would never fire.
 */
public class TimerTaskThrowableIsolationTest {

  /** a server whose sweeper collaborators throw, so the task's pass escapes */
  private static final class ThrowingServer extends ServerImpl {

    private final AtomicBoolean abandoned = new AtomicBoolean();

    ThrowingServer() throws IOException {
      super(null, "http", null, 0, ServerOptions.defaults(), ServerConfig.defaults(), null);
    }

    @Override
    Set<HttpConnection> allConnections() {
      throw new AssertionError("boom-cleaner");
    }

    @Override
    long quietMillis() {
      throw new AssertionError("boom-idle");
    }

    @Override
    void idlePassAbandoned(TimerTask task) {
      abandoned.set(true);
    }

  }

  /**
   * an Error escaping the cleaner pass must not kill the shared Timer thread:
   * the canary scheduled after it still runs.
   */
  @Test
  public void aThrowingCleanerPassDoesNotKillTheTimerThread() throws Exception {
    ThrowingServer server = new ThrowingServer();
    Timer timer = new Timer("test-cleaner-isolation", true);
    try {
      // called directly first: the task itself must swallow the Error
      new ConnectionCleanerTask(server).run();

      CountDownLatch canary = new CountDownLatch(1);
      timer.schedule(new ConnectionCleanerTask(server), 0);
      timer.schedule(new TimerTask() {

        @Override
        public void run() {
          canary.countDown();
        }

      }, 30);
      Assertions.assertTrue(canary.await(3, TimeUnit.SECONDS),
          "a throwable from the cleaner pass killed the shared Timer thread");
    } finally {
      timer.cancel();
      server.stop(0);
    }
  }

  /**
   * an Error escaping the idle-reclaim pass must not kill the timer, and the
   * one-shot latch must still be handed back by run()'s finally (the pass threw
   * before it could do any work).
   */
  @Test
  public void aThrowingIdlePassDoesNotKillTheTimerAndReleasesTheLatch() throws Exception {
    ThrowingServer server = new ThrowingServer();
    Timer timer = new Timer("test-idle-isolation", true);
    try {
      IdleReclaimTask task = new IdleReclaimTask(server);
      task.run();
      Assertions.assertTrue(server.abandoned.get(), "a pass that threw before completing must release the one-shot latch");

      CountDownLatch canary = new CountDownLatch(1);
      timer.schedule(new IdleReclaimTask(server), 0);
      timer.schedule(new TimerTask() {

        @Override
        public void run() {
          canary.countDown();
        }

      }, 30);
      Assertions.assertTrue(canary.await(3, TimeUnit.SECONDS), "a throwable from the idle pass killed the shared Timer thread");
    } finally {
      timer.cancel();
      server.stop(0);
    }
  }

}
