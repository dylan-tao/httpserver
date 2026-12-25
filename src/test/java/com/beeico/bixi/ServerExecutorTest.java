package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * guards for the default executor's dispatch contract (P0-1): the
 * virtual-thread path starts the thread directly instead of through
 * ThreadPerTaskExecutor, so the only lifecycle guarantees it still owes the
 * server are (a) tasks run on a named virtual thread with a monotonic counter,
 * (b) submission after shutdown is rejected so the h2 reader can answer
 * REFUSED_STREAM, and (c) in-flight tasks are NOT interrupted or forgotten by
 * shutdown - they must finish, which is what StopDrainsHttp2Test relies on at
 * server level.
 */
public class ServerExecutorTest {

  private static ServerExecutor virtualThreadExecutor() {
    return new ServerExecutor(ServerConfig.from(new Properties()));
  }

  private static ServerExecutor platformExecutor() {
    Properties props = new Properties();
    props.setProperty("dispatch.virtualThreadEnabled", "false");
    return new ServerExecutor(ServerConfig.from(props));
  }

  @Test
  public void runsOnNamedVirtualThread() throws Exception {
    ServerExecutor executor = virtualThreadExecutor();
    AtomicReference<Thread> seen = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(2);
    executor.execute(() -> {
      seen.set(Thread.currentThread());
      done.countDown();
    });
    executor.execute(done::countDown);
    Assertions.assertTrue(done.await(5, TimeUnit.SECONDS), "task never ran");
    Thread t = seen.get();
    Assertions.assertTrue(t.isVirtual(), "default config must dispatch on virtual threads");
    Assertions.assertTrue(t.getName().startsWith("beeico-bixi-vt-"), "unexpected thread name " + t.getName());
    executor.shutdown();
  }

  /** the shared factory, not a fresh builder per task: the counter must advance */
  @Test
  public void threadNamesUseAnIncreasingCounter() throws Exception {
    ServerExecutor executor = virtualThreadExecutor();
    CountDownLatch done = new CountDownLatch(30);
    java.util.Set<Long> ids = java.util.concurrent.ConcurrentHashMap.newKeySet();
    for (int i = 0; i < 30; i++) {
      executor.execute(() -> {
        String name = Thread.currentThread().getName();
        ids.add(Long.parseLong(name.substring(name.lastIndexOf('-') + 1)));
        done.countDown();
      });
    }
    Assertions.assertTrue(done.await(5, TimeUnit.SECONDS));
    Assertions.assertEquals(ids.size(), 30, "thread names collided, so the factory counter is not shared");
    executor.shutdown();
  }

  @Test
  public void rejectsAfterShutdown() throws Exception {
    ServerExecutor executor = virtualThreadExecutor();
    CountDownLatch ran = new CountDownLatch(1);
    executor.execute(ran::countDown);
    Assertions.assertTrue(ran.await(5, TimeUnit.SECONDS));
    executor.shutdown();
    Assertions.assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {
      throw new AssertionError("must not run after shutdown");
    }));
  }

  /**
   * the replacement drops the live-thread registry, so it must not quietly
   * change what shutdown means: a task already parked when shutdown lands has
   * to run to completion (the drain window depends on it)
   */
  @Test
  public void shutdownLeavesInFlightTasksAlone() throws Exception {
    ServerExecutor executor = virtualThreadExecutor();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    executor.execute(() -> {
      started.countDown();
      try {
        Thread.sleep(300);
      } catch (InterruptedException e) {
        throw new AssertionError("in-flight task was interrupted by shutdown", e);
      }
      finished.countDown();
    });
    Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
    executor.shutdown();
    Assertions.assertTrue(finished.await(5, TimeUnit.SECONDS), "in-flight task did not finish after shutdown");
  }

  @Test
  public void platformPathStillDispatchesAndRejects() throws Exception {
    ServerExecutor executor = platformExecutor();
    AtomicReference<Thread> seen = new AtomicReference<>();
    CountDownLatch ran = new CountDownLatch(1);
    executor.execute(() -> {
      seen.set(Thread.currentThread());
      ran.countDown();
    });
    Assertions.assertTrue(ran.await(5, TimeUnit.SECONDS));
    Assertions.assertFalse(seen.get().isVirtual(), "dispatch.virtualThreadEnabled=false must use platform threads");
    // the two paths have to agree on everything except how a thread is scheduled: an unnamed
    // pool-N-thread-M is unreadable in a dump, and a non-daemon handler thread would let the same
    // switch decide whether a blocked handler keeps the JVM alive
    Assertions.assertTrue(seen.get().isDaemon(), "the platform dispatch thread must be a daemon like a virtual one");
    Assertions.assertTrue(seen.get().getName().startsWith("beeico-bixi-dispatch-"),
        "the platform dispatch thread must be named, got " + seen.get().getName());
    executor.shutdown();
    Assertions.assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {}));
  }

}
