package com.beeico.bixi.extras;

import com.beeico.bixi.api.HeaderMap;

import java.nio.charset.StandardCharsets;

/** extracts the charset parameter from the Content-Type header. */
public class CharsetExtractor {

  /** Creates a charset extractor. */
  public CharsetExtractor() {}

  private static final String DEFAULT_CHARSET = StandardCharsets.ISO_8859_1.name();

  /**
   * Returns the charset parameter of the Content-Type header, or ISO-8859-1 when absent or unsupported.
   * @param headers request headers to inspect
   * @return the charset parameter of the Content-type header, or the default.
   *         (the charset is a Content-Type parameter - Content-Encoding
   *         describes the compression, e.g. gzip, and never carries a charset)
   */
  public static String charset(HeaderMap headers) {
    String value = headers.getFirstNormalized("Content-type");
    if (value == null) {
      return DEFAULT_CHARSET;
    }
    int i = value.indexOf(';');
    while (i >= 0 && i < value.length()) {
      i++;
      while (i < value.length() && Character.isWhitespace(value.charAt(i))) {
        i++;
      }
      int nameStart = i;
      while (i < value.length() && value.charAt(i) != '=' && value.charAt(i) != ';') {
        i++;
      }
      String name = value.substring(nameStart, i).trim();
      if (i >= value.length() || value.charAt(i) != '=') {
        if (i < value.length() && value.charAt(i) == ';') {
          continue;
        }
        break;
      }
      i++; // '='
      while (i < value.length() && Character.isWhitespace(value.charAt(i))) {
        i++;
      }
      String charset;
      if (i < value.length() && value.charAt(i) == '"') {
        // quoted-string: ';' inside quotes belongs to the value, so a naive
        // split could be injected by e.g. profile="a;charset=utf-16"
        i++;
        StringBuilder sb = new StringBuilder();
        boolean closed = false;
        while (i < value.length()) {
          char c = value.charAt(i++);
          if (c == '\\' && i < value.length()) {
            sb.append(value.charAt(i++));
          } else if (c == '"') {
            closed = true;
            break;
          } else {
            sb.append(c);
          }
        }
        if (!closed) {
          return DEFAULT_CHARSET;
        }
        charset = sb.toString().trim();
        int semi = value.indexOf(';', i);
        i = semi;
      } else {
        int start = i;
        while (i < value.length() && value.charAt(i) != ';') {
          i++;
        }
        charset = value.substring(start, i).trim();
      }
      if (name.equalsIgnoreCase("charset") && !charset.isEmpty()) {
        try {
          if (java.nio.charset.Charset.isSupported(charset)) {
            return charset;
          }
        } catch (IllegalArgumentException ignored) {
          // illegal charset-name syntax: keep looking / fall back
        }
      }
      if (i < 0) {
        break;
      }
    }
    return DEFAULT_CHARSET;
  }

}
