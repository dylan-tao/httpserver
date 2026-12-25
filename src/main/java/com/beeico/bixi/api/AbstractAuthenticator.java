package com.beeico.bixi.api;

/** Authentication contract for request middleware. */
public abstract class AbstractAuthenticator {

  /** Creates an authenticator for subclassing. */
  protected AbstractAuthenticator() { /* no-op */ }

  /**
   * Decides whether the request is authenticated, retried, or rejected.
   * @param exchange the request being authenticated
   * @return the authentication outcome
   */
  public abstract AuthResult authenticate(HttpExchange exchange);

}
