package com.beeico.bixi;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Shared rejection/error page body for both h1 and h2 paths. */
final class ErrorHtmlBuilder {

  private ErrorHtmlBuilder() {}

  /** HTML body for a rejected request; status text is appended when known. */
  static byte[] html(int code, String message) {
    StringBuilder body = new StringBuilder(128);
    body.append("<h1>").append(code).append(HttpStatusCode.msg(code)).append("</h1>");
    if (message != null && !message.isEmpty()) {
      body.append(escape(message));
    }
    return body.toString().getBytes(StandardCharsets.UTF_8);
  }

  /** Escapes HTML-significant characters in text that may come from a request. */
  static String escape(String text) {
    Objects.requireNonNull(text, "null text");
    StringBuilder out = new StringBuilder(text.length());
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
