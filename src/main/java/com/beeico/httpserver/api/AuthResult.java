package com.beeico.httpserver.api;

/**
 * Outcome of an {@link Authenticator} decision.
 * <p>A result is one of three explicit cases: the request is authenticated
 * with a principal, it must be retried with credentials, or it is rejected.
 */
public sealed interface AuthResult permits AuthResult.Authenticated, AuthResult.Retry, AuthResult.Rejected {

  /** Authentication succeeded. */
  record Authenticated(HttpPrincipal principal) implements AuthResult {

    public Authenticated {
      java.util.Objects.requireNonNull(principal, "null principal");
    }

  }

  /** The client should be challenged again, by default with 401. */
  record Retry(int status) implements AuthResult {

    public Retry() {
      this(401);
    }

    public Retry {
      if (status < 100 || status > 599) {
        throw new IllegalArgumentException("invalid status: " + status);
      }
    }

  }

  /** The request is rejected, by default with 403. */
  record Rejected(int status) implements AuthResult {

    public Rejected() {
      this(403);
    }

    public Rejected {
      if (status < 100 || status > 599) {
        throw new IllegalArgumentException("invalid status: " + status);
      }
    }

  }

}
