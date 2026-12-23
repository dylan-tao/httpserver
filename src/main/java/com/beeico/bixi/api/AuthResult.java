package com.beeico.bixi.api;

/**
 * Outcome of an {@link Authenticator} decision.
 * <p>A result is one of three explicit cases: the request is authenticated
 * with a principal, it must be retried with credentials, or it is rejected.
 */
public sealed interface AuthResult permits AuthResult.Authenticated, AuthResult.Retry, AuthResult.Rejected {

  /**
   * Authentication succeeded.
   * @param principal the authenticated principal
   */
  record Authenticated(HttpPrincipal principal) implements AuthResult {

    /**
     * Validates the principal and binds it to the result.
     */
    public Authenticated {
      java.util.Objects.requireNonNull(principal, "null principal");
    }

  }

  /**
   * The client should be challenged again, by default with 401.
   * @param status HTTP status code to challenge with
   */
  record Retry(int status) implements AuthResult {

    /**
     * Creates a retry result with the default 401 status.
     */
    public Retry() {
      this(401);
    }

    /**
     * Validates the status code.
     */
    public Retry {
      if (status < 100 || status > 599) {
        throw new IllegalArgumentException("invalid status: " + status);
      }
    }

  }

  /**
   * The request is rejected, by default with 403.
   * @param status HTTP status code to reject with
   */
  record Rejected(int status) implements AuthResult {

    /**
     * Creates a rejected result with the default 403 status.
     */
    public Rejected() {
      this(403);
    }

    /**
     * Validates the status code.
     */
    public Rejected {
      if (status < 100 || status > 599) {
        throw new IllegalArgumentException("invalid status: " + status);
      }
    }

  }

}
