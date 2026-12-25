package com.beeico.bixi.extras;

import com.beeico.bixi.api.HttpExchange;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * library-managed file responses. on plain h1 the body reaches the socket
 * via the kernel sendfile path (FileChannel.transferTo) - the handler
 * thread never copies the bytes; on h2 or TLS the file is streamed through
 * the normal response path.
 * <pre>
 * StaticFileResponder.serve(exchange, path, "application/octet-stream");
 * </pre>
 */
public final class StaticFileResponder {

  private StaticFileResponder() {}

  /**
   * responds with a file body: 200, the given content type, and the file
   * bytes as a fixed-length body.
   * @param ex the exchange
   * @param file the file to send; its size becomes the content length
   * @param contentType the Content-Type to set, or null to leave unset
   * @throws java.io.IOException if writing the response fails
   */
  public static void serve(final HttpExchange ex, final Path file, final String contentType) throws IOException {
    if (file == null || !Files.exists(file)) {
      ex.sendResponseHeaders(404, -1);
      return;
    }
    // a directory/device/fifo is not sendable: without this check sendFile
    // streamed garbage or hung until the idle timeout
    if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
      ex.sendResponseHeaders(403, -1);
      return;
    }
    if (contentType != null) {
      ex.getResponseHeaders().set("Content-Type", contentType);
    }
    if ("HEAD".equals(ex.getRequestMethod())) {
      // only the HEAD path needs the size here: sendFile() stats the file
      // itself for the body path, so calling Files.size up front doubled
      // the stat on every non-HEAD response
      final long len = Files.size(file);
      ex.getResponseHeaders().set("Content-Length", Long.toString(len));
      ex.responseBody().status(200).noBody();
      ex.responseBody().asOutputStream().flush();
      return;
    }
    ex.responseBody().status(200).sendFile(file);
  }

}
