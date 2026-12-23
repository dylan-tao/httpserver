package com.beeico.bixi.api;

import com.beeico.bixi.api.internal.HeaderEntryTable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Case-insensitive, multi-value HTTP header map backed by a specialized
 * flat String-key table. Hot paths use the normalized direct accessors;
 * the {@code List} view methods are conveniences for non-hot callers.
 */
public final class HeaderMap {

  private final HeaderEntryTable map;

  /** non-null while this instance is a lazy single-key overlay of another map */
  private HeaderMap overlayBase;

  private String overlayKey;

  private Object overlayValue;

  public HeaderMap() {
    this(16);
  }

  public HeaderMap(int capacity) {
    map = new HeaderEntryTable(capacity);
  }

  public HeaderMap(Map<String, List<String>> source) {
    this(Math.max(16, source.size() * 2));
    putAll(source);
  }

  public HeaderMap(HeaderMap source) {
    this(Math.max(16, source.size() * 2));
    source.copyInto(this);
  }

  /**
   * Independent copy for callers that must retain headers past exchange close.
   * The returned map is mutable; mutating it does not affect this instance.
   */
  public HeaderMap snapshot() {
    return new HeaderMap(this);
  }

  /**
   * lazy single-key view: reads fall through to {@code base}, while the first
   * mutation materializes a private copy. this keeps header adaptation cheap
   * without letting callers mutate the source map.
   */
  HeaderMap overlayNormalized(String normalizedKey, List<String> values) {
    Objects.requireNonNull(normalizedKey, "null header name");
    checkNormalizedName(normalizedKey);
    checkList(values);
    HeaderMap overlay = new HeaderMap(4);
    overlay.overlayBase = this;
    overlay.overlayKey = normalizedKey;
    overlay.overlayValue = values.size() == 1 ? values.getFirst() : new ArrayList<>(values);
    return overlay;
  }

  /**
   * Returns the normalized (canonical-case) form of a header name.
   * <p>A null name is a contract violation and fails fast with NPE. A name
   * that is not a valid field token (RFC 9110 5.1 tchar) is rejected with
   * IllegalArgumentException: such a name cannot appear on the wire as a
   * field name, and accepting it lets a handler write an unparseable
   * response head. h2 pseudo-header names (:status, :authority...) are
   * exempt: they are valid names in h2's grammar and live in the same map.
   */
  public static String normalize(String key) {
    Objects.requireNonNull(key, "null header name");
    if (key.isEmpty()) {
      return key;
    }
    if (key.charAt(0) != ':' && !isToken(key)) {
      throw new IllegalArgumentException("illegal header name: " + key);
    }
    char first = key.charAt(0);
    if (first == '\r' || first == '\n') {
      throw new IllegalArgumentException("illegal header name");
    }
    char upperFirst = Character.toUpperCase(first);
    boolean canonical = first == upperFirst;
    int foldFrom = canonical ? -1 : 1;
    for (int i = 1; i < key.length(); i++) {
      char c = key.charAt(i);
      if (c == '\r' || c == '\n') {
        throw new IllegalArgumentException("illegal header name");
      }
      if (c != Character.toLowerCase(c)) {
        canonical = false;
        if (foldFrom < 0) {
          foldFrom = i;
        }
      }
    }
    if (canonical) {
      return key;
    }
    char[] chars = key.toCharArray();
    chars[0] = upperFirst;
    if (foldFrom < 0) {
      foldFrom = 1;
    }
    for (int i = foldFrom; i < chars.length; i++) {
      chars[i] = Character.toLowerCase(chars[i]);
    }
    return new String(chars);
  }

  private static void checkValue(String value) {
    Objects.requireNonNull(value, "null header value");
  }

  private static final boolean[] TOKEN_CHARS = new boolean[128];

  static {
    for (char c = 'a'; c <= 'z'; c++) {
      TOKEN_CHARS[c] = true;
    }
    for (char c = 'A'; c <= 'Z'; c++) {
      TOKEN_CHARS[c] = true;
    }
    for (char c = '0'; c <= '9'; c++) {
      TOKEN_CHARS[c] = true;
    }
    for (char c : "!#$%&'*+-.^_`|~".toCharArray()) {
      TOKEN_CHARS[c] = true;
    }
  }

  private static void checkCRLF(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\r' || c == '\n') {
        throw new IllegalArgumentException("illegal header value");
      }
    }
  }

  /** RFC 9110 5.1 field-token test over the tchar set */
  private static boolean isToken(String key) {
    return isToken(key, 0, key.length());
  }

  private static boolean isToken(String key, int from, int to) {
    for (int i = from; i < to; i++) {
      char c = key.charAt(i);
      if (c >= TOKEN_CHARS.length || !TOKEN_CHARS[c]) {
        return false;
      }
    }
    return true;
  }

  /**
   * the *Normalized writers are public and skip normalize()'s token check;
   * an unchecked name is written verbatim into the response head (h1 CRLF
   * injection via a name carrying CR/LF/colon, h2 illegal header). Validate
   * the same grammar normalize() does: a token, or ':' + token for h2
   * pseudo-headers (:status, :authority...).
   */
  private static void checkNormalizedName(String name) {
    Objects.requireNonNull(name, "null header name");
    if (name.isEmpty()) {
      return; // matches normalize()'s existing pass-through
    }
    if (name.charAt(0) == ':') {
      if (name.length() == 1 || !isToken(name, 1, name.length())) {
        throw new IllegalArgumentException("illegal header name: " + name);
      }
      return;
    }
    if (!isToken(name)) {
      throw new IllegalArgumentException("illegal header name: " + name);
    }
  }

  private static void checkList(List<String> values) {
    Objects.requireNonNull(values, "null header value list");
    for (String value : values) {
      checkValue(value);
      checkCRLF(value);
    }
  }

  private Object rawValue(String normalizedKey) {
    if (overlayBase == null) {
      return map.get(normalizedKey);
    }
    if (normalizedKey.equals(overlayKey)) {
      return overlayValue;
    }
    return overlayBase.rawValue(normalizedKey);
  }

  /** Visits effective entries up the overlay chain without materializing any layer. */
  private void forEachEffective(BiConsumer<String, Object> action) {
    HeaderMap base = overlayBase;
    if (base == null) {
      for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
        action.accept(map.keyAt(slot), map.valueAt(slot));
      }
      return;
    }
    base.forEachEffective(action);
    action.accept(overlayKey, overlayValue);
  }

  private void materializeOverlay() {
    if (overlayBase == null) {
      return;
    }
    forEachEffective((key, raw) -> {
      if (raw instanceof List<?> list) {
        List<String> copy = new ArrayList<>(list.size());
        for (Object value : list) {
          copy.add((String) value);
        }
        map.put(key, copy);
      } else {
        map.put(key, raw);
      }
    });
    overlayBase = null;
    overlayKey = null;
    overlayValue = null;
  }

  public static HeaderMap of(String... nameValuePairs) {
    Objects.requireNonNull(nameValuePairs, "null name/value pairs");
    if ((nameValuePairs.length & 1) != 0) {
      throw new IllegalArgumentException("odd number of arguments");
    }
    HeaderMap headers = new HeaderMap();
    for (int i = 0; i < nameValuePairs.length; i += 2) {
      headers.add(nameValuePairs[i], nameValuePairs[i + 1]);
    }
    return headers;
  }

  public static HeaderMap of(Map<String, List<String>> source) {
    return new HeaderMap(source);
  }

  /** parser fast path: the key is already normalized */
  public void addNormalized(String normalizedKey, String value) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    checkValue(value);
    checkCRLF(value);
    Object raw = rawValue(normalizedKey);
    if (raw == null) {
      map.put(normalizedKey, value);
    } else if (raw instanceof String single) {
      List<String> values = new ArrayList<>(2);
      values.add(single);
      values.add(value);
      map.put(normalizedKey, values);
    } else {
      ((List<String>) raw).add(value);
    }
  }

  public void add(String key, String value) {
    addNormalized(normalize(key), value);
  }

  /** normalized setter used on the response path */
  public void setNormalized(String normalizedKey, String value) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    checkValue(value);
    checkCRLF(value);
    map.put(normalizedKey, value);
  }

  public void set(String key, String value) {
    setNormalized(normalize(key), value);
  }

  public String getFirst(String key) {
    return getFirstNormalized(normalize(key));
  }

  /** no normalize, no List view: the hot lookup */
  public String getFirstNormalized(String normalizedKey) {
    Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      return single;
    }
    if (raw instanceof List<?> values && !values.isEmpty()) {
      return (String) values.getFirst();
    }
    return null;
  }

  /** case-insensitive comma-token test with no split/trim allocation. */
  public boolean containsTokenNormalized(String normalizedKey, String token) {
    Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      return containsTokenValue(single, token);
    }
    if (raw instanceof List<?> values) {
      for (Object value : values) {
        if (containsTokenValue((String) value, token)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean containsTokenValue(String value, String token) {
    int i = 0;
    int n = value.length();
    int tokenLen = token.length();
    while (i < n) {
      while (i < n && isOws(value.charAt(i))) {
        i++;
      }
      int start = i;
      while (i < n && value.charAt(i) != ',') {
        i++;
      }
      int end = i;
      while (end > start && isOws(value.charAt(end - 1))) {
        end--;
      }
      if (end - start == tokenLen && value.regionMatches(true, start, token, 0, tokenLen)) {
        return true;
      }
      if (i < n) {
        i++;
      }
    }
    return false;
  }

  private static boolean isOws(char c) {
    return c == ' ' || c == '\t';
  }

  /** visits every raw value under an already-normalized key without building a List view. */
  public void forEachRawValue(String normalizedKey, Consumer<String> action) {
    Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      action.accept(single);
    } else if (raw instanceof List<?> values) {
      for (Object value : values) {
        action.accept((String) value);
      }
    }
  }

  public boolean containsNormalized(String normalizedKey) {
    return rawValue(normalizedKey) != null;
  }

  /** number of values stored under an already-normalized key */
  public int countNormalized(String normalizedKey) {
    Object raw = rawValue(normalizedKey);
    if (raw == null) {
      return 0;
    }
    return raw instanceof List<?> values ? values.size() : 1;
  }

  public void removeNormalized(String normalizedKey) {
    materializeOverlay();
    map.put(normalizedKey, null);
  }

  private List<String> listViewNormalized(String normalizedKey) {
    Object raw = rawValue(normalizedKey);
    if (raw instanceof List<?> values) {
      return (List<String>) values;
    }
    if (raw instanceof String single) {
      List<String> values = new ArrayList<>(1);
      values.add(single);
      return values;
    }
    return null;
  }

  /** convenience List view; single values are wrapped in a fresh mutable list */
  public List<String> get(Object key) {
    if (key == null) {
      throw new NullPointerException("null header name");
    }
    return key instanceof String name ? listViewNormalized(normalize(name)) : null;
  }

  /** normalized setter: replaces all values under an already-normalized key */
  public List<String> putNormalized(String normalizedKey, List<String> values) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    List<String> previous = listViewNormalized(normalizedKey);
    checkList(values);
    Object stored = values.size() == 1 ? values.getFirst() : new ArrayList<>(values);
    map.put(normalizedKey, stored);
    return previous;
  }

  /** convenience setter: replaces all values for a key */
  public List<String> put(String key, List<String> values) {
    return putNormalized(normalize(key), values);
  }

  public void putAll(Map<? extends String, ? extends List<String>> source) {
    Objects.requireNonNull(source);
    for (Map.Entry<? extends String, ? extends List<String>> entry : source.entrySet()) {
      put(entry.getKey(), entry.getValue());
    }
  }

  public List<String> remove(Object key) {
    if (key == null) {
      throw new NullPointerException("null header name");
    }
    if (!(key instanceof String name)) {
      return null;
    }
    List<String> previous = get(name);
    removeNormalized(normalize(name));
    return previous;
  }

  public boolean containsKey(Object key) {
    if (key == null) {
      throw new NullPointerException("null header name");
    }
    return key instanceof String name && containsNormalized(normalize(name));
  }

  public boolean containsValue(Object value) {
    if (value == null) {
      throw new NullPointerException("null header value");
    }
    materializeOverlay();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      Object raw = map.valueAt(slot);
      if (raw instanceof List<?> stored) {
        if (stored.equals(value)) {
          return true;
        }
      } else if (raw.equals(value)) {
        return true;
      } else if (value instanceof List<?> list && list.size() == 1 && raw.equals(list.getFirst())) {
        return true;
      }
    }
    return false;
  }

  public int size() {
    if (overlayBase == null) {
      return map.size();
    }
    int baseSize = overlayBase.size();
    boolean had = overlayBase.rawValue(overlayKey) != null;
    boolean has = overlayValue != null;
    if (has) {
      return had ? baseSize : baseSize + 1;
    }
    return had ? baseSize - 1 : baseSize;
  }

  public boolean isEmpty() { return size() == 0; }

  public void clear() {
    materializeOverlay();
    map.clear();
  }

  /** allocation-free raw slot access for response-head assembly */
  public int nextEntry(int from) {
    materializeOverlay();
    return map.nextEntry(from);
  }

  public String keyAt(int slot) {
    materializeOverlay();
    return map.keyAt(slot);
  }

  public Object rawValueAt(int slot) {
    materializeOverlay();
    return map.valueAt(slot);
  }

  public void forEachRaw(BiConsumer<String, Object> action) {
    materializeOverlay();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      action.accept(map.keyAt(slot), map.valueAt(slot));
    }
  }

  /**
   * Independent {@code Map} snapshot for callers that must interoperate with
   * {@code Map}-based APIs. Keys are normalized header names and each value
   * is an unmodifiable list in wire order; mutating the returned map (or the
   * source, afterwards) never affects the other side. This class deliberately
   * does not implement {@code Map} itself: its case-insensitive, multi-value
   * and normalized-key contract does not fit the {@code Map} equals/entrySet
   * semantics.
   */
  public Map<String, List<String>> toMap() {
    materializeOverlay();
    Map<String, List<String>> copy = new java.util.LinkedHashMap<>(Math.max(4, map.size() * 2));
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      Object raw = map.valueAt(slot);
      List<String> values;
      if (raw instanceof List<?> stored) {
        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) stored;
        values = List.copyOf(list);
      } else {
        values = List.of((String) raw);
      }
      copy.put(map.keyAt(slot), values);
    }
    return copy;
  }

  public void copyInto(HeaderMap target) {
    materializeOverlay();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      String key = map.keyAt(slot);
      Object raw = map.valueAt(slot);
      if (raw instanceof String single) {
        target.setNormalized(key, single);
      } else {
        target.putNormalized(key, (List<String>) raw);
      }
    }
  }

  @Override
  public String toString() {
    materializeOverlay();
    StringBuilder sb = new StringBuilder("HeaderMap { {");
    boolean first = true;
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      if (!first) {
        sb.append(", ");
      }
      first = false;
      String key = map.keyAt(slot);
      Object raw = map.valueAt(slot);
      sb.append(key).append('=').append(raw);
    }
    return sb.append("} }").toString();
  }

}
