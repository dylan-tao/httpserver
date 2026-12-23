package com.beeico.bixi.api;

/** Authentication contract for request middleware. */
public abstract class Authenticator {

  /** Creates an authenticator for subclassing. */
  public Authenticator() {}

  /**
   * Decides whether the request is authenticated, retried, or rejected.
   * @param exchange the request being authenticated
   * @return the authentication outcome
   */
  public abstract AuthResult authenticate(HttpExchange exchange);

}
