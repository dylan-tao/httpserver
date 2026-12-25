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

  /** NULL_HEADER_NAME. */
  private static final String NULL_HEADER_NAME = "null header name";

  /** map. */
  private final HeaderEntryTable map;

  /** non-null while this instance is a lazy single-key overlay of another map */
  private HeaderMap overlayBase;

  /** overlayKey. */
  private String overlayKey;

  /** overlayValue. */
  private Object overlayValue;

  /** TOKEN_CHARS. */
  private static final boolean[] TOKEN_CHARS = new boolean[128];

  /**
   * Creates an empty map with a small initial capacity.
   */

  public HeaderMap() {
    this(16);
  }

  /**
   * Creates an empty map sized for at least the given number of entries.
   * @param capacity expected number of distinct header names
   */

  public HeaderMap(final int capacity) {
    map = new HeaderEntryTable(capacity);
  }

  /**
   * Creates a map populated from a name-to-values map, normalizing every key.
   * @param source header names and their values; neither map nor lists are retained
   */

  public HeaderMap(final Map<String, List<String>> source) {
    this(Math.max(16, source.size() * 2));
    putAll(source);
  }

  /**
   * Creates an independent copy of another header map.
   * @param source map to copy; later mutations on either side do not affect the other
   */

  public HeaderMap(final HeaderMap source) {
    this(Math.max(16, source.size() * 2));
    this.overlayBase = null;
    this.overlayKey = null;
    this.overlayValue = null;
    source.copyInto(this);
  }

  /**
   * Independent copy for callers that must retain headers past exchange close.
   * The returned map is mutable; mutating it does not affect this instance.
   * @return an independent mutable copy
   */
  public HeaderMap snapshot() {
    return new HeaderMap(this);
  }

  /**
   * lazy single-key view: reads fall through to {@code base}, while the first
   * mutation materializes a private copy. this keeps header adaptation cheap
   * without letting callers mutate the source map.
   */
  HeaderMap overlayNormalized(final String normalizedKey, final List<String> values) {
    Objects.requireNonNull(normalizedKey, NULL_HEADER_NAME);
    checkNormalizedName(normalizedKey);
    checkList(values);
    final HeaderMap overlay = new HeaderMap(4);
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
   * @param key the header name to normalize
   * @return the canonical-case header name
   */
  public static String normalize(final String key) {
    Objects.requireNonNull(key, NULL_HEADER_NAME);
    if (key.isEmpty()) {
      return key;
    }
    if (key.charAt(0) != ':' && !isToken(key)) {
      throw new IllegalArgumentException("illegal header name: " + key);
    }
    final char first = key.charAt(0);
    rejectCrLf(first);
    final char upperFirst = Character.toUpperCase(first);
    boolean canonical = first == upperFirst;
    int foldFrom = canonical ? -1 : 1;
    for (int i = 1; i < key.length(); i++) {
      final char c = key.charAt(i);
      rejectCrLf(c);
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
    final char[] chars = key.toCharArray();
    chars[0] = upperFirst;
    for (int i = foldFrom; i < chars.length; i++) {
      chars[i] = Character.toLowerCase(chars[i]);
    }
    return new String(chars);
  }

  private static void rejectCrLf(final char c) {
    if (c == '\r' || c == '\n') {
      throw new IllegalArgumentException("illegal header name");
    }
  }

  private static void checkValue(final String value) {
    Objects.requireNonNull(value, "null header value");
  }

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
    for (final char c : "!#$%&'*+-.^_`|~".toCharArray()) {
      TOKEN_CHARS[c] = true;
    }
  }

  private static void checkCRLF(final String value) {
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c == '\r' || c == '\n') {
        throw new IllegalArgumentException("illegal header value");
      }
    }
  }

  /** RFC 9110 5.1 field-token test over the tchar set */
  private static boolean isToken(final String key) {
    return isToken(key, 0, key.length());
  }

  private static boolean isToken(final String key, final int from, final int to) {
    for (int i = from; i < to; i++) {
      final char c = key.charAt(i);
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
  private static void checkNormalizedName(final String name) {
    Objects.requireNonNull(name, NULL_HEADER_NAME);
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

  private static void checkList(final List<String> values) {
    Objects.requireNonNull(values, "null header value list");
    for (final String value : values) {
      checkValue(value);
      checkCRLF(value);
    }
  }

  private Object rawValue(final String normalizedKey) {
    if (overlayBase == null) {
      return map.get(normalizedKey);
    }
    if (normalizedKey.equals(overlayKey)) {
      return overlayValue;
    }
    return overlayBase.rawValue(normalizedKey);
  }

  /** Visits effective entries up the overlay chain without materializing any layer. */
  private void forEachEffective(final BiConsumer<String, Object> action) {
    final HeaderMap base = overlayBase;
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
        final List<String> copy = new ArrayList<>(list.size());
        for (final Object value : list) {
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

  /**
   * Creates a map from alternating name/value arguments.
   * @param nameValuePairs alternating header names and values
   * @return the populated map
   * @throws IllegalArgumentException if an odd number of arguments is supplied
   */

  public static HeaderMap of(final String... nameValuePairs) {
    Objects.requireNonNull(nameValuePairs, "null name/value pairs");
    if ((nameValuePairs.length & 1) != 0) {
      throw new IllegalArgumentException("odd number of arguments");
    }
    final HeaderMap headers = new HeaderMap();
    for (int i = 0; i < nameValuePairs.length; i += 2) {
      headers.add(nameValuePairs[i], nameValuePairs[i + 1]);
    }
    return headers;
  }

  /**
   * Creates a map populated from a name-to-values map.
   * @param source header names and their values
   * @return the populated map
   */

  public static HeaderMap of(final Map<String, List<String>> source) {
    return new HeaderMap(source);
  }

  /**
   * parser fast path: the key is already normalized
   * @param normalizedKey already-normalized header name
   * @param value header value to append
   */
  public void addNormalized(final String normalizedKey, final String value) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    checkValue(value);
    checkCRLF(value);
    final Object raw = rawValue(normalizedKey);
    if (raw == null) {
      map.put(normalizedKey, value);
    } else if (raw instanceof String single) {
      final List<String> values = new ArrayList<>(2);
      values.add(single);
      values.add(value);
      map.put(normalizedKey, values);
    } else {
      stringValues(raw).add(value);
    }
  }

  /**
   * Appends a value under the given header name, normalizing the name.
   * @param key header name (case-insensitive)
   * @param value header value to append
   */

  public void add(final String key, final String value) {
    addNormalized(normalize(key), value);
  }

  /**
   * normalized setter used on the response path
   * @param normalizedKey already-normalized header name
   * @param value the new single value
   */
  public void setNormalized(final String normalizedKey, final String value) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    checkValue(value);
    checkCRLF(value);
    map.put(normalizedKey, value);
  }

  /**
   * Replaces all values of the given header name with a single value.
   * @param key header name (case-insensitive)
   * @param value the new single value
   */

  public void set(final String key, final String value) {
    setNormalized(normalize(key), value);
  }

  /**
   * Returns the first value of the given header name.
   * @param key header name (case-insensitive)
   * @return the first value, or {@code null} when absent
   */

  public String getFirst(final String key) {
    return getFirstNormalized(normalize(key));
  }

  /**
   * no normalize, no List view: the hot lookup
   * @param normalizedKey already-normalized header name
   * @return the first value, or {@code null} when absent
   */
  public String getFirstNormalized(final String normalizedKey) {
    final Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      return single;
    }
    if (raw instanceof List<?> values && !values.isEmpty()) {
      return (String) values.getFirst();
    }
    return null;
  }

  /**
   * case-insensitive comma-token test with no split/trim allocation.
   * @param normalizedKey already-normalized header name
   * @param token comma-separated token to look for
   * @return {@code true} when the token appears
   */
  public boolean containsTokenNormalized(final String normalizedKey, final String token) {
    final Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      return containsTokenValue(single, token);
    }
    if (raw instanceof List<?> values) {
      for (final Object value : values) {
        if (containsTokenValue((String) value, token)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean containsTokenValue(final String value, final String token) {
    int i = 0;
    final int n = value.length();
    final int tokenLen = token.length();
    while (i < n) {
      while (i < n && isOws(value.charAt(i))) {
        i++;
      }
      final int start = i;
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

  private static boolean isOws(final char c) {
    return c == ' ' || c == '\t';
  }

  /**
   * visits every raw value under an already-normalized key without building a List view.
   * @param normalizedKey already-normalized header name
   * @param action receives each raw value in order
   */
  public void forEachRawValue(final String normalizedKey, final Consumer<String> action) {
    final Object raw = rawValue(normalizedKey);
    if (raw instanceof String single) {
      action.accept(single);
    } else if (raw instanceof List<?> values) {
      for (final Object value : values) {
        action.accept((String) value);
      }
    }
  }

  /**
   * Tests whether a key has at least one value.
   * @param normalizedKey already-normalized header name
   * @return {@code true} when the key is present
   */

  public boolean containsNormalized(final String normalizedKey) {
    return rawValue(normalizedKey) != null;
  }

  /**
   * number of values stored under an already-normalized key
   * @param normalizedKey already-normalized header name
   * @return the number of values, zero when absent
   */
  public int countNormalized(final String normalizedKey) {
    final Object raw = rawValue(normalizedKey);
    if (raw == null) {
      return 0;
    }
    return raw instanceof List<?> values ? values.size() : 1;
  }

  /**
   * Removes all values under an already-normalized key.
   * @param normalizedKey already-normalized header name
   */

  public void removeNormalized(final String normalizedKey) {
    materializeOverlay();
    map.put(normalizedKey, null);
  }

  private static List<String> stringValues(final Object raw) {
    return (List<String>) raw;
  }

  private List<String> listViewNormalized(final String normalizedKey) {
    final Object raw = rawValue(normalizedKey);
    if (raw instanceof List<?> values) {
      return stringValues(values);
    }
    if (raw instanceof String single) {
      final List<String> values = new ArrayList<>(1);
      values.add(single);
      return values;
    }
    return null;
  }

  /**
   * convenience List view; single values are wrapped in a fresh mutable list
   * @param key header name
   * @return a list view, or {@code null} when absent
   */
  public List<String> get(final Object key) {
    Objects.requireNonNull(key, NULL_HEADER_NAME);
    return key instanceof String name ? listViewNormalized(normalize(name)) : null;
  }

  /**
   * normalized setter: replaces all values under an already-normalized key
   * @param normalizedKey already-normalized header name
   * @param values complete replacement values
   * @return the previous values, or {@code null} when absent
   */
  public List<String> putNormalized(final String normalizedKey, final List<String> values) {
    materializeOverlay();
    checkNormalizedName(normalizedKey);
    final List<String> previous = listViewNormalized(normalizedKey);
    checkList(values);
    final Object stored = values.size() == 1 ? values.getFirst() : new ArrayList<>(values);
    map.put(normalizedKey, stored);
    return previous;
  }

  /**
   * convenience setter: replaces all values for a key
   * @param key header name
   * @param values complete replacement values
   * @return the previous values, or {@code null} when absent
   */
  public List<String> put(final String key, final List<String> values) {
    return putNormalized(normalize(key), values);
  }

  /**
   * Adds or replaces every entry of the given map.
   * @param source header names and their complete value lists
   */

  public void putAll(final Map<String, ? extends List<String>> source) {
    Objects.requireNonNull(source);
    for (final Map.Entry<String, ? extends List<String>> entry : source.entrySet()) {
      put(entry.getKey(), entry.getValue());
    }
  }

  /**
   * Removes a header name and returns its previous values.
   * @param key header name; must not be {@code null}
   * @return the previous values, or {@code null} when absent
   */

  public List<String> remove(final Object key) {
    Objects.requireNonNull(key, NULL_HEADER_NAME);
    if (!(key instanceof String name)) {
      return null;
    }
    final List<String> previous = get(name);
    removeNormalized(normalize(name));
    return previous;
  }

  /**
   * Tests whether a header name is present.
   * @param key header name; must not be {@code null}
   * @return {@code true} when the key is present
   */

  public boolean containsKey(final Object key) {
    Objects.requireNonNull(key, NULL_HEADER_NAME);
    return key instanceof String name && containsNormalized(normalize(name));
  }

  /**
   * Tests whether any single value or value list equals the given value.
   * @param value single value or list to look for; must not be {@code null}
   * @return {@code true} when a matching value exists
   */

  public boolean containsValue(final Object value) {
    Objects.requireNonNull(value, "null header value");
    materializeOverlay();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      final Object raw = map.valueAt(slot);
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

  /**
   * Returns the number of distinct header names.
   * @return the number of keys
   */

  public int size() {
    if (overlayBase == null) {
      return map.size();
    }
    final int baseSize = overlayBase.size();
    final boolean had = overlayBase.rawValue(overlayKey) != null;
    final boolean has = overlayValue != null;
    if (has) {
      return had ? baseSize : baseSize + 1;
    }
    return had ? baseSize - 1 : baseSize;
  }

  /**
   * Tests whether the map holds no header names.
   * @return {@code true} when {@link #size()} is zero
   */

  public boolean isEmpty() { return size() == 0; }

  /**
   * Removes all entries.
   */

  public void clear() {
    materializeOverlay();
    map.clear();
  }

  /**
   * allocation-free raw slot access for response-head assembly
   * @param from starting slot, typically {@code 0} or the previous result {@code + 1}
   * @return the next slot index, or {@code -1} when exhausted
   */
  public int nextEntry(final int from) {
    materializeOverlay();
    return map.nextEntry(from);
  }

  /**
   * Returns the key of an entry previously obtained from {@link #nextEntry(int)}.
   * @param slot slot index returned by {@link #nextEntry(int)}
   * @return the normalized header name
   */

  public String keyAt(final int slot) {
    materializeOverlay();
    return map.keyAt(slot);
  }

  /**
   * Returns the raw stored value of an entry previously obtained from {@link #nextEntry(int)}.
   * @param slot slot index returned by {@link #nextEntry(int)}
   * @return the stored value ({@code String} or {@code List<String>})
   */

  public Object rawValueAt(final int slot) {
    materializeOverlay();
    return map.valueAt(slot);
  }

  /**
   * Invokes the action for every entry with its raw stored value.
   * @param action receives the normalized key and the stored {@code String} or {@code List<String>}
   */

  public void forEachRaw(final BiConsumer<String, Object> action) {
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
   * @return an independent map of normalized names to unmodifiable value lists
   */
  public Map<String, List<String>> toMap() {
    materializeOverlay();
    final Map<String, List<String>> copy = java.util.LinkedHashMap.newLinkedHashMap(Math.max(4, map.size() * 2));
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      final Object raw = map.valueAt(slot);
      final List<String> values;
      if (raw instanceof List<?> stored) {
        values = List.copyOf(stringValues(stored));
      } else {
        values = List.of((String) raw);
      }
      copy.put(map.keyAt(slot), values);
    }
    return copy;
  }

  /**
   * Copies every entry into another map, replacing existing entries there.
   * @param target destination map
   */

  public void copyInto(final HeaderMap target) {
    materializeOverlay();
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      final String key = map.keyAt(slot);
      final Object raw = map.valueAt(slot);
      if (raw instanceof String single) {
        target.setNormalized(key, single);
      } else {
        target.putNormalized(key, stringValues(raw));
      }
    }
  }

  @Override
  public String toString() {
    materializeOverlay();
    final StringBuilder sb = new StringBuilder("HeaderMap { {");
    boolean first = true;
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      if (!first) {
        sb.append(", ");
      }
      first = false;
      final String key = map.keyAt(slot);
      final Object raw = map.valueAt(slot);
      sb.append(key).append('=').append(raw);
    }
    return sb.append("} }").toString();
  }

}
