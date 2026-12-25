package com.beeico.bixi.api;

import java.security.Principal;

/**
 * Authenticated principal.
 * @param username the authenticated user name
 * @param realm the authentication realm
 */
public record HttpPrincipal(String username, String realm) implements Principal {

  @Override
  public String getName() { return realm + ":" + username; }

  @Override
  public String toString() {
    return getName();
  }

  @Override
  public int hashCode() {
    return (username + realm).hashCode();
  }

  @Override
  public boolean equals(final Object other) {
    return other instanceof HttpPrincipal(String username1, String realm1) && username.equals(username1)
        && realm.equals(realm1);
  }

}
