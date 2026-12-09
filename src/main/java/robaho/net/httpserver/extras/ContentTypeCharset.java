package robaho.net.httpserver.extras;

import robaho.net.httpserver.api.HeaderMap;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * extracts the charset parameter from the Content-Type header. the 1.x name
 * was {@code ContentEncoding} - misleading (that header describes response
 * compression, e.g. gzip, and never carries a charset), so 2.0 renamed it
 * (see MIGRATION.md).
 */
public class ContentTypeCharset {

  private static final String DEFAULT_CHARSET = StandardCharsets.ISO_8859_1.name();

  /**
   * @return the charset parameter of the Content-type header, or the default.
   *         (the charset is a Content-Type parameter - Content-Encoding
   *         describes the compression, e.g. gzip, and never carries a charset)
   */
  public static String charset(HeaderMap headers) {
    String value = headers.getFirst("Content-type");
    if (value == null) {
      return DEFAULT_CHARSET;
    }
    for (String part : value.split(";")) {
      String parameter = part.trim();
      if (parameter.regionMatches(true, 0, "charset=", 0, "charset=".length())) {
        String charset = parameter.substring("charset=".length()).trim();
        if (charset.length() >= 2 && charset.startsWith("\"") && charset.endsWith("\"")) {
          charset = charset.substring(1, charset.length() - 1);
        }
        if (!charset.isEmpty()) {
          return charset;
        }
      }
    }
    return DEFAULT_CHARSET;
  }

}
