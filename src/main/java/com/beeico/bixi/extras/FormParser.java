package com.beeico.bixi.extras;

import com.beeico.bixi.api.ServerConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parse url-encoded requests.
 */
public final class FormParser {

  /** Creates a form parser. */
  private FormParser() { /* static parser only */ }

  /**
   * parse a form whose size cap is the JVM-wide default rather than the cap of the server that
   * received it: a caller holding an exchange should hand it over instead
   * @param encoding the content encoding or null for the default encoding
   * @param is the request body stream to read
   * @return a map of the provided parameters
   * @throws IOException if reading fails or a configured form limit is exceeded
   * @see #parse(String, InputStream, ServerConfig)
   */
  public static Map<String, List<String>> parse(final String encoding, final InputStream is) throws IOException {
    return parse(encoding, is, ServerConfig.defaults());
  }

  /**
   * parse with the effective per-server configuration
   * @param encoding the content encoding, or {@code null} for the platform default
   * @param is the request body stream to read
   * @param config server configuration supplying the form limits
   * @return a map of decoded parameter names to their values
   * @throws java.io.IOException if reading fails or a configured form limit is exceeded
   */
  public static Map<String, List<String>> parse(String encoding, final InputStream is, final ServerConfig config)
      throws IOException {
    if (encoding == null) {
      encoding = Charset.defaultCharset().name();
    }
    final String data = readFormBody(is, config.getFormMaxSize(), encoding);
    if (data.isEmpty()) {
      return HashMap.newHashMap(0);
    }
    // data is of the form:
    // a=b&b=c%12...
    // Let us parse in two phases - we wait until everything is parsed before
    // we decoded it - this makes it possible for us to look for the
    // special _charset_ param which can hold the charset the form is encoded in.
    //
    // http://www.crazysquirrel.com/computing/general/form-encoding.jspx
    // https://bugzilla.mozilla.org/show_bug.cgi?id=18643
    //
    // NB: _charset_ must always be used with accept-charset and it must have the same value
    // index-based scanning instead of split(): no intermediate String[]
    // arrays and no regex machinery (split also allocates a copy of every
    // segment). trailing '&' produce empty segments that split() silently
    // drops, so trim them for identical behavior
    int end = data.length();
    while (end > 0 && data.charAt(end - 1) == '&') {
      end--;
    }
    final Map<String, List<String>> params = new LinkedHashMap<>();
    collectRawParams(data, end, params, config.getFormMaxParamCount());
    encoding = resolveDeclaredCharset(params, encoding);
    return decodeParams(params, encoding);
  }

  private static String readFormBody(final InputStream is, final long maxContentLength, final String encoding)
      throws IOException {
    final ByteArrayOutputStream os = new ByteArrayOutputStream();
    final byte[] buffer = new byte[1024];
    int bytesRead;
    long total = 0;
    while ((bytesRead = is.read(buffer)) != -1) {
      total += bytesRead;
      if (maxContentLength != ServerConfig.UNLIMITED && total > maxContentLength) {
        throw new IOException("form content of " + total + " bytes exceeds the limit of " + maxContentLength + " bytes");
      }
      os.write(buffer, 0, bytesRead);
    }
    // toString(charset) decodes the internal buffer directly: the previous
    // toByteArray() + new String() made a full extra copy of the body
    return os.toString(encoding);
  }

  private static void collectRawParams(final String data, final int end, final Map<String, List<String>> params,
      final int maxParams) throws IOException {
    int paramCount = 0;
    int start = 0;
    while (start < end) {
      int amp = data.indexOf('&', start);
      if (amp == -1 || amp >= end) {
        amp = end;
      }
      final String keyValue = data.substring(start, amp);
      final int eq = keyValue.indexOf('=');
      final String key = eq == -1 ? keyValue : keyValue.substring(0, eq);
      final String value = eq == -1 ? null : keyValue.substring(eq + 1);

      final List<String> values = params.computeIfAbsent(key, ignored -> new ArrayList<>());
      if (value != null) {
        values.add(value);
      } else {
        // a parameter without '=' ("agree&name=x"): servlet
        // semantics (and QueryParameters) keep it with an empty
        // value instead of dropping it
        values.add("");
      }
      paramCount++;
      if (maxParams != ServerConfig.UNLIMITED && paramCount > maxParams) {
        throw new IOException(
            "number of request parameters %d is higher than maximum of %d, aborting. Can be configured using 'beeico.bixi.form.maxParamCount'"
                .formatted(paramCount, maxParams));
      }
      start = amp + 1;
    }
  }

  private static String resolveDeclaredCharset(final Map<String, List<String>> params, final String encoding)
      throws IOException {
    final List<String> charsetParam = params.get("_charset_");
    // the empty-string guard: a valueless "_charset_" token (the
    // valueless-key rule keeps it as "") would poison encoding with ""
    // and fail the whole parse with UnsupportedEncodingException
    if (charsetParam == null || charsetParam.isEmpty()) {
      return encoding;
    }
    final String raw = charsetParam.getFirst();
    if (raw.isEmpty()) {
      return encoding;
    }
    // _charset_ is a form field, so its value is URL-encoded; decode it
    // first and only trust it when it names an installed charset. an
    // invalid/unknown declaration falls back to the caller's encoding
    // instead of aborting the whole parse
    String declared = null;
    try {
      declared = decode(raw, encoding);
    } catch (IOException ignored) {
      // malformed escape in the declaration: ignore the hint
    }
    if (declared != null && !declared.isEmpty()) {
      try {
        if (Charset.isSupported(declared)) {
          return declared;
        }
      } catch (IllegalArgumentException ignored) {
        // illegal charset name: fall back to the caller's encoding
      }
    }
    return encoding;
  }

  private static Map<String, List<String>> decodeParams(final Map<String, List<String>> params, final String encoding)
      throws IOException {
    // We're ready to decode the params. Keys are decoded BEFORE grouping so
    // that "a=1" and "%61=2" merge into a single entry (servlet semantics).
    final Map<String, List<String>> decodedParams = LinkedHashMap.newLinkedHashMap(params.size());
    for (final var e : params.entrySet()) {
      final String key = decode(e.getKey(), encoding);
      for (final String value : e.getValue()) {
        final String decodedValue = value == null ? null : decode(value, encoding);
        final List<String> values = decodedParams.computeIfAbsent(key, ignored -> new ArrayList<>());
        if (decodedValue != null) {
          values.add(decodedValue);
        }
      }
    }
    return decodedParams;
  }

  private static String decode(final String value, final String encoding) throws IOException {
    try {
      return URLDecoder.decode(value, encoding);
    } catch (IllegalArgumentException e) {
      // malformed percent encoding (e.g. "%zz"): report as a client error
      // instead of an uncaught IllegalArgumentException
      throw new IOException("invalid url-encoded form value: " + value, e);
    }
  }

}
