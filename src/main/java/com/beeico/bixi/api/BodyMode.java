package com.beeico.bixi.api;

/** How the response body is framed after status/header normalization. */
public enum BodyMode {
  /**
   * No body is sent (for example 204 or HEAD responses).
   */
  NO_BODY,
  /**
   * Body length is known up front and framed with {@code Content-Length}.
   */
  FIXED_LENGTH,
  /**
   * Body length is unknown; the body is framed with chunked encoding on h1 and DATA frames on h2.
   */
  STREAMED,
  /**
   * Raw tunneled bytes after an upgrade or CONNECT.
   */
  RAW_TUNNEL,
  /**
   * Interim (1xx) or protocol-switching response without a final body.
   */
  INFORMATIONAL
}
