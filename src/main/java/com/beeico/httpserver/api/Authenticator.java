package com.beeico.httpserver.api;

/** Authentication contract for request middleware. */
public abstract class Authenticator {

  /** Decides whether the request is authenticated, retried, or rejected. */
  public abstract AuthResult authenticate(HttpExchange exchange);

}
