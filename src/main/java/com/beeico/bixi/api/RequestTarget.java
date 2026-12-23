package com.beeico.bixi.api;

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

  private volatile String rawTargetView;

  private volatile IllegalArgumentException uriFailure;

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

  /**
   * Creates a request target from an already parsed URI.
   * @param uri the request URI
   * @return the immutable target
   */
  public static RequestTarget from(URI uri) {
    Objects.requireNonNull(uri, "null uri");
    // URI.getPath() already percent-decodes; apply the same dot-segment
    // normalisation as the other constructors so h1 routing cannot be
    // bypassed with /public/%2e%2e/admin
    return new RequestTarget(uri.toString(), uri.getScheme(), uri.getAuthority(), uri.getRawPath(), uri.getRawQuery(),
        removeDotSegments(uri.getPath()), uri.getQuery(), uri);
  }

  /**
   * Parses a raw request target in origin, absolute or authority form.
   * @param rawTarget the unparsed request target
   * @return the immutable target
   * @throws java.lang.NullPointerException if {@code rawTarget} is {@code null}
   */
  public static RequestTarget ofRaw(String rawTarget) {
    Objects.requireNonNull(rawTarget, "null raw target");
    int schemeEnd = rawTarget.indexOf("://");
    if (schemeEnd > 0 && isScheme(rawTarget.substring(0, schemeEnd))) {
      String scheme = rawTarget.substring(0, schemeEnd);
      int authorityStart = schemeEnd + 3;
      int pathStart = authorityStart;
      while (pathStart < rawTarget.length()) {
        char c = rawTarget.charAt(pathStart);
        if (c == '/' || c == '?') {
          break;
        }
        pathStart++;
      }
      return ofWire(rawTarget, scheme, rawTarget.substring(authorityStart, pathStart), rawTarget.substring(pathStart));
    }
    if (isAuthorityForm(rawTarget)) {
      return new RequestTarget(rawTarget, null, rawTarget, null, null, null, null, null);
    }
    return ofWire(rawTarget, null, null, rawTarget);
  }

  private static RequestTarget ofWire(String rawTarget, String scheme, String authority, String pathAndQuery) {
    String rawPath = pathAndQuery;
    String rawQuery = null;
    int q = pathAndQuery.indexOf('?');
    if (q >= 0) {
      rawPath = pathAndQuery.substring(0, q);
      rawQuery = pathAndQuery.substring(q + 1);
    }
    String path = decodePath(rawPath);
    String query = rawQuery == null || rawQuery.indexOf('%') < 0 ? rawQuery : decodeQuery(rawQuery);
    return new RequestTarget(rawTarget, scheme, authority, rawPath, rawQuery, path, query, null);
  }

  private static boolean isScheme(String value) {
    if (value.isEmpty() || !Character.isLetter(value.charAt(0))) {
      return false;
    }
    for (int i = 1; i < value.length(); i++) {
      char c = value.charAt(i);
      if (!Character.isLetterOrDigit(c) && c != '+' && c != '-' && c != '.') {
        return false;
      }
    }
    return true;
  }

  private static boolean isAuthorityForm(String target) {
    int colon = target.lastIndexOf(':');
    if (colon <= 0 || colon == target.length() - 1) {
      return false;
    }
    if (target.indexOf('/') >= 0 || target.indexOf('?') >= 0 || target.indexOf('#') >= 0) {
      return false;
    }
    for (int i = colon + 1; i < target.length(); i++) {
      if (!Character.isDigit(target.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Creates a target from raw URI components, as carried by HTTP/2 pseudo-headers.
   * @param scheme raw scheme, or {@code null}
   * @param authority raw authority, or {@code null}
   * @param path raw path, or {@code null}
   * @param query raw query, or {@code null}
   * @return the immutable target
   */
  public static RequestTarget ofComponents(String scheme, String authority, String path, String query) {
    // honor the same decoded-view contract as from()/ofRaw(): h2 supplies
    // the raw :path/:query on the wire, so routing must decode them or the
    // same request routes differently over h1 and h2 (e.g. %2F, %20)
    String decodedPath = decodePath(path);
    String decodedQuery = query == null || query.indexOf('%') < 0 ? query : decodeQuery(query);
    return new RequestTarget(null, scheme, authority, path, query, decodedPath, decodedQuery, null);
  }

  private static String decodePath(String rawPath) {
    if (rawPath == null || rawPath.isEmpty()) {
      return rawPath;
    }
    String decoded;
    if (rawPath.indexOf('%') < 0) {
      decoded = rawPath;
    } else {
      try {
        decoded = new URI(rawPath).getPath();
      } catch (URISyntaxException e) {
        // preserve the raw form for API callers; h2 rejects malformed
        // percent escapes in the request validator before routing. still
        // collapse literal dot segments so a malformed escape cannot smuggle
        // a traversal past routing.
        return removeDotSegments(rawPath);
      }
    }
    // RFC 3986 5.2.4: normalise dot segments after percent-decoding so
    // "/public/%2e%2e/admin" cannot match a "/public" context while the
    // normalised path is "/admin" (path-traversal / routing bypass)
    return removeDotSegments(decoded);
  }

  private static String removeDotSegments(String path) {
    if (path == null || path.indexOf('.') < 0 || path.indexOf('/') < 0) {
      return path;
    }
    String in = path;
    StringBuilder out = new StringBuilder(path.length());
    while (!in.isEmpty()) {
      if (in.startsWith("../")) {
        in = in.substring(3);
      } else if (in.startsWith("./")) {
        in = in.substring(2);
      } else if (in.startsWith("/./")) {
        in = in.substring(2);
      } else if (in.equals("/.")) {
        in = "/";
      } else if (in.startsWith("/../")) {
        in = in.substring(3);
        removeLastSegment(out);
      } else if (in.equals("/..")) {
        in = "/";
        removeLastSegment(out);
      } else if (in.equals(".") || in.equals("..")) {
        in = "";
      } else {
        int start = in.charAt(0) == '/' ? 1 : 0;
        int next = in.indexOf('/', start);
        if (next < 0) {
          out.append(in);
          in = "";
        } else {
          out.append(in, 0, next);
          in = in.substring(next);
        }
      }
    }
    return out.toString();
  }

  private static void removeLastSegment(StringBuilder out) {
    int slash = out.lastIndexOf("/");
    if (slash >= 0) {
      out.setLength(slash);
    } else {
      out.setLength(0);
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

  /**
   * Returns the raw request target as received.
   * @return the raw target
   */
  public String rawTarget() {
    String raw = rawTarget;
    if (raw != null) {
      return raw;
    }
    String view = rawTargetView;
    if (view != null) {
      return view;
    }
    view = toURI().toString();
    rawTargetView = view;
    return view;
  }

  /**
   * Returns the scheme, if known.
   * @return the scheme, or {@code null}
   */
  public String scheme() {
    return scheme;
  }

  /**
   * Returns the authority, if present.
   * @return the authority, or {@code null}
   */
  public String authority() {
    return authority;
  }

  /**
   * Returns the raw (still percent-encoded) path.
   * @return the raw path, or {@code null}
   */
  public String rawPath() {
    return rawPath;
  }

  /**
   * Returns the raw (still percent-encoded) query.
   * @return the raw query, or {@code null}
   */
  public String rawQuery() {
    return rawQuery;
  }

  /**
   * Returns the decoded path with dot segments removed.
   * @return the decoded path, or {@code null}
   */
  public String path() {
    return path;
  }

  /**
   * Returns the decoded query.
   * @return the decoded query, or {@code null}
   */
  public String query() {
    return query;
  }

  /**
   * Returns the URI form, parsed lazily and cached.
   * @return the immutable URI
   * @throws java.lang.IllegalArgumentException if the target cannot be represented as a URI
   */
  public URI toURI() {
    URI cached = uri;
    if (cached != null) {
      return cached;
    }
    IllegalArgumentException failure = uriFailure;
    if (failure != null) {
      throw failure;
    }
    synchronized (this) {
      cached = uri;
      if (cached != null) {
        return cached;
      }
      failure = uriFailure;
      if (failure != null) {
        throw failure;
      }
      try {
        URI built;
        if (rawTarget != null) {
          built = new URI(rawTarget);
        } else if (rawPath != null && rawPath.startsWith("/")) {
          // ofComponents() carries raw :path/:query on the wire: build the
          // URI from raw components so percent-encoding survives (the
          // multi-arg constructor takes decoded values and would turn %2F
          // into a path separator and %26 into a query separator)
          StringBuilder raw = new StringBuilder();
          if (scheme != null) {
            raw.append(scheme).append(':');
          }
          if (authority != null) {
            raw.append("//").append(authority);
          }
          raw.append(rawPath);
          if (rawQuery != null) {
            raw.append('?').append(rawQuery);
          }
          try {
            built = new URI(raw.toString());
          } catch (URISyntaxException invalidRaw) {
            built = new URI(scheme, authority, path, query, null);
          }
        } else {
          built = new URI(scheme, authority, path, query, null);
        }
        uri = built;
        return built;
      } catch (URISyntaxException e) {
        if (authority != null && scheme == null && rawPath == null) {
          try {
            URI built = new URI(null, authority, null, null, null);
            uri = built;
            return built;
          } catch (URISyntaxException ignored) {
            // fall through to the original failure
          }
        }
        failure = new IllegalArgumentException("invalid request target: " + rawTarget, e);
        uriFailure = failure;
        throw failure;
      }
    }
  }

}
