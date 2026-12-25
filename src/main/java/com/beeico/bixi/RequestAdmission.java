package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;

/**
 * Protocol-independent request admission helpers shared by h1 and h2 dispatch.
 */
final class RequestAdmission {

  private RequestAdmission() {}

  /** true when a declared body length exceeds the opt-in request body cap */
  static boolean exceedsDeclaredBodyLimit(final long declaredLength, final long limit) {
    return limit != ServerConfig.UNLIMITED && declaredLength > limit;
  }

  /** parse a declared Content-Length; returns -1 when malformed (the parser rejects it later) */
  static long parseDeclaredContentLength(final String value) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

}
