package com.beeico.httpserver.api;

import java.security.Principal;

/** Authenticated principal. */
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
  public boolean equals(Object other) {
    return other instanceof HttpPrincipal(String username1, String realm1) && username.equals(username1)
        && realm.equals(realm1);
  }

}
