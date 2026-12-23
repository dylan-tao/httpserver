package com.beeico.bixi.api;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;

/** HTTP Basic authentication contract. */
public abstract class BasicAuthenticator extends Authenticator {

  protected final String realm;

  private final Charset charset;

  public BasicAuthenticator(String realm) {
    this(realm, StandardCharsets.UTF_8);
  }

  public BasicAuthenticator(String realm, Charset charset) {
    Objects.requireNonNull(realm, "null realm");
    Objects.requireNonNull(charset, "null charset");
    if (realm.isEmpty()) {
      throw new IllegalArgumentException("realm must not be empty");
    }
    for (int i = 0; i < realm.length(); i++) {
      if (realm.charAt(i) == '"' && (i == 0 || realm.charAt(i - 1) != '\\')) {
        throw new IllegalArgumentException("realm invalid: " + realm);
      }
    }
    this.realm = realm;
    this.charset = charset;
  }

  public String getRealm() { return realm; }

  public abstract boolean checkCredentials(String username, String password);

  @Override
  public AuthResult authenticate(HttpExchange exchange) {
    String challenge = "Basic realm=\"" + realm + "\"";
    if (!charset.equals(StandardCharsets.ISO_8859_1)) {
      challenge += ", charset=\"" + charset.name() + "\"";
    }

    String authorization = exchange.getRequestHeaders().getFirstNormalized("Authorization");
    if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
      return retry(exchange, challenge);
    }
    try {
      String decoded = new String(Base64.getDecoder().decode(authorization.substring(6)), charset);
      int colon = decoded.indexOf(':');
      if (colon < 0) {
        return retry(exchange, challenge);
      }
      String username = decoded.substring(0, colon);
      String password = decoded.substring(colon + 1);
      if (checkCredentials(username, password)) {
        return new AuthResult.Authenticated(new HttpPrincipal(username, realm));
      }
      return retry(exchange, challenge);
    } catch (IllegalArgumentException e) {
      return retry(exchange, challenge);
    }
  }

  private static AuthResult retry(HttpExchange exchange, String challenge) {
    // RFC 9110 11.6.1: the challenge belongs on the 401 response only; setting
    // it before the credential check leaked it onto every authenticated 200
    exchange.getResponseHeaders().setNormalized("Www-authenticate", challenge);
    return new AuthResult.Retry();
  }

}
