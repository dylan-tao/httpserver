package com.beeico.bixi;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Shared rejection/error page body for both h1 and h2 paths. */
final class ErrorHtmlBuilder {

  private ErrorHtmlBuilder() {}

  /** HTML body for a rejected request; status text is appended when known. */
  static byte[] html(final int code, final String message) {
    return htmlString(code, message).getBytes(StandardCharsets.UTF_8);
  }

  /** same error page as a String, for the h1 reply writer that encodes ISO-8859-1 */
  static String htmlString(final int code, final String message) {
    final StringBuilder body = new StringBuilder(128);
    body.append("<h1>").append(code).append(HttpStatusCode.msg(code)).append("</h1>");
    if (message != null && !message.isEmpty()) {
      body.append(escape(message));
    }
    return body.toString();
  }

  /** Escapes HTML-significant characters in text that may come from a request. */
  static String escape(final String text) {
    Objects.requireNonNull(text, "null text");
    final StringBuilder out = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      switch (text.charAt(i)) {
        case '&' -> out.append("&amp;");
        case '<' -> out.append("&lt;");
        case '>' -> out.append("&gt;");
        case '"' -> out.append("&quot;");
        default -> out.append(text.charAt(i));
      }
    }
    return out.toString();
  }

}
