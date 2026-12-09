package robaho.net.httpserver.api;

import java.security.Principal;

/** Authenticated principal. */
public class HttpPrincipal implements Principal {

  private final String username;

  private final String realm;

  public HttpPrincipal(String username, String realm) {
    this.username = username;
    this.realm = realm;
  }

  public String getUsername() { return username; }

  public String getRealm() { return realm; }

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
    return other instanceof HttpPrincipal p && username.equals(p.username) && realm.equals(p.realm);
  }

}
