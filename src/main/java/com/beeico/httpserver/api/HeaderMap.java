package com.beeico.httpserver.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import com.beeico.httpserver.internal.OpenAddressMap;

/**
 * Case-insensitive, multi-value HTTP header map backed by a single
 * {@link OpenAddressMap}. Hot paths use the normalized direct accessors;
 * the {@code List} view methods are conveniences for non-hot callers.
 */
public final class HeaderMap {

  private final OpenAddressMap<String, Object> map;

  public HeaderMap() {
    this(16);
  }

  public HeaderMap(int capacity) {
    map = new OpenAddressMap<>(capacity);
  }

  public HeaderMap(Map<String, List<String>> source) {
    this(Math.max(16, source.size() * 2));
    putAll(source);
  }

  public HeaderMap(HeaderMap source) {
    this(Math.max(16, source.size() * 2));
    source.copyInto(this);
  }

  public static String normalize(String key) {
    Objects.requireNonNull(key, "null header name");
    if (key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) {
      throw new IllegalArgumentException("illegal header name");
    }
    if (key.isEmpty()) {
      return key;
    }
    char[] chars = key.toCharArray();
    chars[0] = Character.toUpperCase(chars[0]);
    for (int i = 1; i < chars.length; i++) {
      chars[i] = Character.toLowerCase(chars[i]);
    }
    return new String(chars);
  }

  static int slowFold(String s) {
    int hash = 0;
    for (int i = 0; i < s.length(); i++) {
      hash = 31 * hash + Character.toLowerCase(s.charAt(i));
    }
    return hash;
  }

  private static void checkValue(String value) {
    Objects.requireNonNull(value, "null header value");
  }

  private static void checkCRLF(String value) {
    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
      throw new IllegalArgumentException("illegal header value");
    }
  }

  private static void checkList(List<String> values) {
    Objects.requireNonNull(values, "null header value list");
    for (String value : values) {
      checkValue(value);
      checkCRLF(value);
    }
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
    checkValue(value);
    checkCRLF(value);
    Object raw = map.get(normalizedKey);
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
    Object raw = map.get(normalizedKey);
    if (raw instanceof String single) {
      return single;
    }
    if (raw instanceof List<?> values && !values.isEmpty()) {
      return (String) values.get(0);
    }
    return null;
  }

  /** case-insensitive comma-token test with no split/trim allocation. */
  public boolean containsTokenNormalized(String normalizedKey, String token) {
    Object raw = map.get(normalizedKey);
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
    Object raw = map.get(normalizedKey);
    if (raw instanceof String single) {
      action.accept(single);
    } else if (raw instanceof List<?> values) {
      for (Object value : values) {
        action.accept((String) value);
      }
    }
  }

  public boolean containsNormalized(String normalizedKey) {
    return map.get(normalizedKey) != null;
  }

  /** number of values stored under an already-normalized key */
  public int countNormalized(String normalizedKey) {
    Object raw = map.get(normalizedKey);
    if (raw == null) {
      return 0;
    }
    return raw instanceof List<?> values ? values.size() : 1;
  }

  public void removeNormalized(String normalizedKey) {
    map.put(normalizedKey, null);
  }

  private List<String> listViewNormalized(String normalizedKey) {
    Object raw = map.get(normalizedKey);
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
    List<String> previous = listViewNormalized(normalizedKey);
    checkList(values);
    Object stored = values.size() == 1 ? values.get(0) : new ArrayList<>(values);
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
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      Object raw = map.valueAt(slot);
      if (raw instanceof List<?> stored) {
        if (stored.equals(value)) {
          return true;
        }
      } else if (raw.equals(value)) {
        return true;
      } else if (value instanceof List<?> list && list.size() == 1 && raw.equals(list.get(0))) {
        return true;
      }
    }
    return false;
  }

  public int size() {
    return map.size();
  }

  public boolean isEmpty() { return map.size() == 0; }

  public void clear() {
    map.clear();
  }

  /** allocation-free raw slot access for response-head assembly */
  public int nextEntry(int from) {
    return map.nextEntry(from);
  }

  public String keyAt(int slot) {
    return map.keyAt(slot);
  }

  public Object rawValueAt(int slot) {
    return map.valueAt(slot);
  }

  public void forEachRaw(BiConsumer<String, Object> action) {
    for (int slot = map.nextEntry(0); slot >= 0; slot = map.nextEntry(slot + 1)) {
      action.accept(map.keyAt(slot), map.valueAt(slot));
    }
  }

  public void copyInto(HeaderMap target) {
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

  public int mapSizeForTest() {
    return map.size();
  }

  @Override
  public String toString() {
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
