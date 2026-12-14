package com.beeico.httpserver.api;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;

/**
 * Lightweight view of the request target.
 * <p>Instances are immutable and may be retained beyond the exchange. The URI
 * form is created lazily, so handlers that only need path/query do not pay for
 * URI parsing or URI memo lookups.</p>
 */
public final class RequestTarget {

  private final String rawTarget;

  private final String scheme;

  private final String authority;

  private final String rawPath;

  private final String rawQuery;

  private final String path;

  private final String query;

  private volatile URI uri;

  private RequestTarget(String rawTarget, String scheme, String authority, String rawPath, String rawQuery, String path,
      String query, URI uri) {
    this.rawTarget = rawTarget;
    this.scheme = scheme;
    this.authority = authority;
    this.rawPath = rawPath;
    this.rawQuery = rawQuery;
    this.path = path;
    this.query = query;
    this.uri = uri;
  }

  public static RequestTarget from(URI uri) {
    Objects.requireNonNull(uri, "null uri");
    return new RequestTarget(uri.toString(), uri.getScheme(), uri.getAuthority(), uri.getRawPath(), uri.getRawQuery(),
        uri.getPath(), uri.getQuery(), uri);
  }

  public static RequestTarget ofRaw(String rawTarget) {
    Objects.requireNonNull(rawTarget, "null raw target");
    String rawPath = rawTarget;
    String rawQuery = null;
    int q = rawTarget.indexOf('?');
    if (q >= 0) {
      rawPath = rawTarget.substring(0, q);
      rawQuery = rawTarget.substring(q + 1);
    }
    String path = decodePath(rawPath);
    String query = rawQuery == null || rawQuery.indexOf('%') < 0 ? rawQuery : decodeQuery(rawQuery);
    return new RequestTarget(rawTarget, null, null, rawPath, rawQuery, path, query, null);
  }

  public static RequestTarget ofComponents(String scheme, String authority, String path, String query) {
    return new RequestTarget(null, scheme, authority, path, query, path, query, null);
  }

  private static String decodePath(String rawPath) {
    if (rawPath == null || rawPath.indexOf('%') < 0) {
      return rawPath;
    }
    try {
      return new URI(rawPath).getPath();
    } catch (URISyntaxException e) {
      return rawPath;
    }
  }

  private static String decodeQuery(String rawQuery) {
    if (rawQuery == null || rawQuery.indexOf('%') < 0) {
      return rawQuery;
    }
    try {
      return new URI("?" + rawQuery).getQuery();
    } catch (URISyntaxException e) {
      return rawQuery;
    }
  }

  public String rawTarget() {
    if (rawTarget != null) {
      return rawTarget;
    }
    URI u = toURI();
    return u.toString();
  }

  public String scheme() {
    return scheme;
  }

  public String authority() {
    return authority;
  }

  public String rawPath() {
    return rawPath;
  }

  public String rawQuery() {
    return rawQuery;
  }

  public String path() {
    return path;
  }

  public String query() {
    return query;
  }

  public URI toURI() {
    URI cached = uri;
    if (cached != null) {
      return cached;
    }
    try {
      URI built;
      if (rawTarget != null && scheme == null && authority == null) {
        built = new URI(rawTarget);
      } else {
        built = new URI(scheme, authority, path, query, null);
      }
      uri = built;
      return built;
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("invalid request target: " + rawTarget, e);
    }
  }

}
