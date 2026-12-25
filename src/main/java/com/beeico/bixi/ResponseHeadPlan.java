package com.beeico.bixi;

import com.beeico.bixi.api.BodyMode;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.ResponseDescriptor;

/**
 * Protocol-independent normalization of a response header commit.
 * <p>
 * Both {@link ExchangeImpl} and {@link Http2ExchangeImpl} use the same plan for status/body
 * semantics and framing-header removal, while the protocol encoders remain responsible for the
 * wire representation (h1 status line/chunked/close-delimited, h2 HEADERS frames).
 */
final class ResponseHeadPlan {

  /** status. */
  final int status;

  /** contentLength. */
  final long contentLength;

  /** descriptor. */
  final ResponseDescriptor descriptor;

  /** informational. */
  final boolean informational;

  /** head. */
  final boolean head;

  /** connect. */
  final boolean connect;

  /** suppressContentLength. */
  final boolean suppressContentLength;

  /** suppressBody. */
  final boolean suppressBody;

  private ResponseHeadPlan(final int status, final long contentLength, final ResponseDescriptor descriptor,
      final boolean informational, final boolean head, final boolean connect, final boolean suppressContentLength,
      final boolean suppressBody) {
    this.status = status;
    this.contentLength = contentLength;
    this.descriptor = descriptor;
    this.informational = informational;
    this.head = head;
    this.connect = connect;
    this.suppressContentLength = suppressContentLength;
    this.suppressBody = suppressBody;
  }

  static ResponseHeadPlan of(final int status, final long requestedLength, final String method, final String protocol) {
    final ResponseDescriptor descriptor = ResponseDescriptor.of(status, requestedLength, method, protocol);
    final boolean head = "HEAD".equalsIgnoreCase(method);
    final boolean connect = "CONNECT".equalsIgnoreCase(method);
    return new ResponseHeadPlan(descriptor.status(), descriptor.contentLength(), descriptor, descriptor.isInformational(), head,
        connect, descriptor.suppressesContentLength(), descriptor.suppressesBody());
  }

  BodyMode bodyMode() {
    return descriptor.bodyMode();
  }

  /** 1xx/204/205/304 must never carry Content-Length or Transfer-Encoding */
  void removeBodylessFramingHeaders(final HeaderMap headers) {
    headers.removeNormalized("Content-length");
    headers.removeNormalized("Transfer-encoding");
  }

  /**
   * remove the connection-specific header fields from a response about to be committed: the fixed
   * set plus every field named by a handler-set Connection header. removing via put(null) does not
   * shift slots, so the scan stays valid while mutating.
   */
  static void stripHopByHopResponseHeaders(final HeaderMap headers) {
    String connectionValue = null;
    for (int slot = headers.nextEntry(0); slot >= 0; slot = headers.nextEntry(slot + 1)) {
      final String name = headers.keyAt(slot);
      if (name.charAt(0) == ':') {
        continue;
      }
      // capture the Connection value BEFORE removal: Connection itself is
      // in the hop-by-hop set, and its named fields go with it
      if (name.equalsIgnoreCase("Connection")) {
        connectionValue = headers.getFirstNormalized(name);
      }
      if (isHopByHop(name)) {
        headers.removeNormalized(name);
      }
    }
    if (connectionValue != null) {
      for (final String token : connectionValue.split(",")) {
        final String named = token.trim();
        if (!named.isEmpty() && !named.equalsIgnoreCase("close") && !named.equalsIgnoreCase("keep-alive")) {
          headers.removeNormalized(HeaderMap.normalize(named));
        }
      }
    }
  }

  private static boolean isHopByHop(final String name) {
    return name.equalsIgnoreCase("Connection") || name.equalsIgnoreCase("Keep-alive")
        || name.equalsIgnoreCase("Proxy-connection") || name.equalsIgnoreCase("Transfer-encoding")
        || name.equalsIgnoreCase("Upgrade");
  }

}
