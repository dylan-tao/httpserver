package com.beeico.bixi.extras;

import com.beeico.bixi.api.HeaderMap;

import java.nio.charset.StandardCharsets;

/** extracts the charset parameter from the Content-Type header. */
public final class CharsetExtractor {

  /** name. */
  private static final String DEFAULT_CHARSET = StandardCharsets.ISO_8859_1.name();

  /** Creates a charset extractor. */
  private CharsetExtractor() { /* static helpers only */ }

  /**
   * Returns the charset parameter of the Content-Type header, or ISO-8859-1 when absent or unsupported.
   * @param headers request headers to inspect
   * @return the charset parameter of the Content-type header, or the default.
   *         (the charset is a Content-Type parameter - Content-Encoding
   *         describes the compression, e.g. gzip, and never carries a charset)
   */
  public static String charset(final HeaderMap headers) {
    final String value = headers.getFirstNormalized("Content-type");
    if (value == null) {
      return DEFAULT_CHARSET;
    }
    int i = value.indexOf(';');
    while (i >= 0 && i < value.length()) {
      final ParamResult result = scanNextParameter(value, i);
      if (result.charset() != null) {
        return result.charset();
      }
      i = result.next();
    }
    return DEFAULT_CHARSET;
  }

  private record ParamResult(String charset, int next) {}

  private record QuotedValue(String value, int next) {}

  /** scans one ';'-prefixed parameter; returns a supported charset when found */
  private static ParamResult scanNextParameter(final String value, final int semicolon) {
    int i = skipWhitespace(value, semicolon + 1);
    final int nameStart = i;
    while (i < value.length() && value.charAt(i) != '=' && value.charAt(i) != ';') {
      i++;
    }
    final String name = value.substring(nameStart, i).trim();
    if (i >= value.length() || value.charAt(i) != '=') {
      // a valueless parameter: continue to the next ';' or stop at end
      final int next = i < value.length() && value.charAt(i) == ';' ? i : -1;
      return new ParamResult(null, next);
    }
    i = skipWhitespace(value, i + 1);
    final ValueResult parsed = parseParameterValue(value, i);
    if (parsed == null) {
      return new ParamResult(null, -1); // unterminated quoted-string
    }
    if (name.equalsIgnoreCase("charset") && isSupported(parsed.value())) {
      return new ParamResult(parsed.value(), parsed.next());
    }
    return new ParamResult(null, parsed.next());
  }

  private record ValueResult(String value, int next) {}

  /** parses a quoted or token parameter value starting at index i */
  private static ValueResult parseParameterValue(final String value, int i) {
    if (i < value.length() && value.charAt(i) == '"') {
      final QuotedValue quoted = readQuotedValue(value, i);
      return quoted == null ? null : new ValueResult(quoted.value(), quoted.next());
    }
    final int start = i;
    while (i < value.length() && value.charAt(i) != ';') {
      i++;
    }
    return new ValueResult(value.substring(start, i).trim(), i);
  }

  private static int skipWhitespace(final String value, int i) {
    while (i < value.length() && Character.isWhitespace(value.charAt(i))) {
      i++;
    }
    return i;
  }

  private static QuotedValue readQuotedValue(final String value, int i) {
    // quoted-string: ';' inside quotes belongs to the value, so a naive
    // split could be injected by e.g. profile="a;charset=utf-16"
    i++;
    final StringBuilder sb = new StringBuilder();
    boolean closed = false;
    while (i < value.length()) {
      final char c = value.charAt(i++);
      if (c == '\\' && i < value.length()) {
        sb.append(value.charAt(i++));
      } else if (c == '"') {
        closed = true;
        break;
      } else {
        sb.append(c);
      }
    }
    return closed ? new QuotedValue(sb.toString().trim(), value.indexOf(';', i)) : null;
  }

  private static boolean isSupported(final String charset) {
    if (charset.isEmpty()) {
      return false;
    }
    try {
      return java.nio.charset.Charset.isSupported(charset);
    } catch (IllegalArgumentException ignored) {
      // illegal charset-name syntax: keep looking / fall back
      return false;
    }
  }

}
