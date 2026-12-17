package com.beeico.httpserver.testutil;

import java.util.function.BooleanSupplier;

/**
 * Wait for an observable state instead of waiting a fixed time.
 * <p>A fixed sleep is wrong in both directions: too short on a loaded runner and
 * the test silently exercises a different code path, too long and it is the
 * suite's floor time. Use this where the state being waited for is observable.
 * Where a test deliberately simulates latency (a slow upstream, a drip-fed body,
 * a blocked writer) the sleep IS the scenario and stays.
 */
public final class Await {

  /** default poll step: every waiter in this suite currently uses 10-50ms */
  private static final long STEP_MILLIS = 10;

  private Await() {}

  /**
   * Polls {@code condition} until it holds or {@code timeoutMillis} elapses.
   * @return the condition's final value - callers assert on it so a timeout
   *         reports the state the test actually saw
   */
  public static boolean until(long timeoutMillis, BooleanSupplier condition) throws InterruptedException {
    return until(timeoutMillis, STEP_MILLIS, condition);
  }

  public static boolean until(long timeoutMillis, long stepMillis, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (System.currentTimeMillis() < deadline) {
      if (condition.getAsBoolean()) {
        return true;
      }
      Thread.sleep(stepMillis);
    }
    return condition.getAsBoolean();
  }

}
