package com.beeico.bixi.http2.hpack;

/** HeaderField. */
public class HeaderField {

  /** name. */
  public String name;

  /** value. */
  public String value;

  /** normalizedName. */
  public String normalizedName;

  /**
   * first-char case caches shared by the decode path (normalize, upper)
   * and the encode path (lowercase): header names are a small repeating
   * set, and the two-String conversion allocated 3 objects per field.
   * bounded - on overflow the concat fallback applies (names are attacker
   * controllable, so the caches must not grow unbounded)
   */
  private static final java.util.concurrent.ConcurrentHashMap<String, String> UPPER_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** String. */
  private static final java.util.concurrent.ConcurrentHashMap<String, String> LOWER_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** CASE_CACHE_MAX. */
  private static final int CASE_CACHE_MAX = 256;

  /** HeaderField. */
  public HeaderField() { /* no-op */ }

  /** HeaderField. */
  public HeaderField(final String name, final String value) {
    this.name = name;
    this.value = value;
    this.normalizedName = normalize(name);
  }

  public String getName() { return name; }

  /** setName. */
  public void setName(final String name, final String normalizedName) {
    this.name = name;
    this.normalizedName = normalizedName;
  }

  public String getValue() { return value; }

  public void setValue(final String value) { this.value = value; }

  @Override
  public String toString() {
    return name + ": " + value;
  }

  /** isPseudoHeader. */
  public boolean isPseudoHeader() { return name.startsWith(":"); }

  /** normalize. */
  public static String normalize(final String value) {
    return cachedCase(value, UPPER_CACHE, true);
  }

  /**
   * lowercase every character: the HPACK encoder must emit lowercase header
   * names (RFC 9113 8.2.1). Lowercasing only the first character produced
   * mixed-case names such as {@code content-Type}, which is illegal on the
   * wire and rejected by strict peers.
   */
  static String lowercase(final String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    boolean already = true;
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        already = false;
        break;
      }
    }
    if (already) {
      return value;
    }
    final String cached = LOWER_CACHE.get(value);
    if (cached != null) {
      return cached;
    }
    final String converted = value.toLowerCase(java.util.Locale.ROOT);
    if (LOWER_CACHE.size() < CASE_CACHE_MAX) {
      LOWER_CACHE.putIfAbsent(value, converted);
    }
    return converted;
  }

  private static String cachedCase(final String value, final java.util.concurrent.ConcurrentHashMap<String, String> cache,
      final boolean upper) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    // already in the target case for its first char: the whole string is
    // canonical (only the first char is ever transformed), so skip the
    // cache lookup entirely - steady-state names hit this path
    final char first = value.charAt(0);
    final char c0 = upper ? Character.toUpperCase(first) : Character.toLowerCase(first);
    if (c0 == first) {
      return value;
    }
    final String cached = cache.get(value);
    if (cached != null) {
      return cached;
    }
    final String converted = c0 + value.substring(1);
    if (cache.size() < CASE_CACHE_MAX) {
      cache.putIfAbsent(value, converted);
    }
    return converted;
  }

  /**
   * drop both case memos. they are bounded, but nothing ever released them, so an
   * attacker who sprays distinct header names keeps that footprint for the life of
   * the process even after the connections are gone. the memos exist purely to skip
   * a first-char concat, so clearing them costs the next request one allocation per
   * name and no correctness at all - which makes them safe for an idle pass.
   * @return how many entries were held
   */
  public static int clearCaseCaches() {
    final int held = UPPER_CACHE.size() + LOWER_CACHE.size();
    UPPER_CACHE.clear();
    LOWER_CACHE.clear();
    return held;
  }

  /**
   * Encode an ASCII-only header name/value straight into a caller scratch.
   * Returns the byte count, or -1 if the string contains non-ASCII (the
   * caller then falls back to {@code String.getBytes(UTF_8)}). HTTP header
   * names and the vast majority of response values are ASCII, so this
   * removes the per-field byte[] allocation on the h2 response path.
   */
  public static int asciiInto(final String value, final byte[] scratch) {
    final int n = value.length();
    if (n > scratch.length) {
      return -1;
    }
    for (int i = 0; i < n; i++) {
      final char c = value.charAt(i);
      if (c > 0x7F) {
        return -1;
      }
      scratch[i] = (byte) c;
    }
    return n;
  }

}
