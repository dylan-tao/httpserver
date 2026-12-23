package com.beeico.bixi.http2.hpack;

public class HeaderField {

  public String name;

  public String value;

  public String normalizedName;

  public HeaderField() {}

  public HeaderField(String name, String value) {
    this.name = name;
    this.value = value;
    this.normalizedName = normalize(name);
  }

  public String getName() { return name; }

  public void setName(String name) {
    this.name = name;
    this.normalizedName = normalize(name);
  }

  public void setName(String name, String normalizedName) {
    this.name = name;
    this.normalizedName = normalizedName;
  }

  public String getValue() { return value; }

  public void setValue(String value) { this.value = value; }

  @Override
  public String toString() {
    return name + ": " + value;
  }

  public boolean isPseudoHeader() { return name.startsWith(":"); }

  /**
   * first-char case caches shared by the decode path (normalize, upper)
   * and the encode path (lowercase): header names are a small repeating
   * set, and the two-String conversion allocated 3 objects per field.
   * bounded - on overflow the concat fallback applies (names are attacker
   * controllable, so the caches must not grow unbounded)
   */
  private static final java.util.concurrent.ConcurrentHashMap<String, String> UPPER_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final java.util.concurrent.ConcurrentHashMap<String, String> LOWER_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final int CASE_CACHE_MAX = 256;

  public static String normalize(String value) {
    return cachedCase(value, UPPER_CACHE, true);
  }

  /**
   * lowercase every character: the HPACK encoder must emit lowercase header
   * names (RFC 9113 8.2.1). Lowercasing only the first character produced
   * mixed-case names such as {@code content-Type}, which is illegal on the
   * wire and rejected by strict peers.
   */
  static String lowercase(String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    boolean already = true;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        already = false;
        break;
      }
    }
    if (already) {
      return value;
    }
    String cached = LOWER_CACHE.get(value);
    if (cached != null) {
      return cached;
    }
    String converted = value.toLowerCase(java.util.Locale.ROOT);
    if (LOWER_CACHE.size() < CASE_CACHE_MAX) {
      LOWER_CACHE.putIfAbsent(value, converted);
    }
    return converted;
  }

  private static String cachedCase(String value, java.util.concurrent.ConcurrentHashMap<String, String> cache, boolean upper) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    // already in the target case for its first char: the whole string is
    // canonical (only the first char is ever transformed), so skip the
    // cache lookup entirely - steady-state names hit this path
    char first = value.charAt(0);
    char c0 = upper ? Character.toUpperCase(first) : Character.toLowerCase(first);
    if (c0 == first) {
      return value;
    }
    String cached = cache.get(value);
    if (cached != null) {
      return cached;
    }
    String converted = c0 + value.substring(1);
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
    int held = UPPER_CACHE.size() + LOWER_CACHE.size();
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
  public static int asciiInto(String value, byte[] scratch) {
    int n = value.length();
    if (n > scratch.length) {
      return -1;
    }
    for (int i = 0; i < n; i++) {
      char c = value.charAt(i);
      if (c > 0x7F) {
        return -1;
      }
      scratch[i] = (byte) c;
    }
    return n;
  }

}
