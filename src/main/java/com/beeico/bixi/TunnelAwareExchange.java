package com.beeico.bixi;

/**
 * Narrow package-private view used by the tracked filter-chain wrapper to release the tunnel
 * exclusion without reaching into the concrete exchange implementation.
 */
@FunctionalInterface
interface TunnelAwareExchange {

  /** isTunnelHandedOff. */
  boolean isTunnelHandedOff();

}
