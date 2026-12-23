package com.beeico.bixi;

import com.beeico.bixi.api.AbstractResponseBody;
import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.BodyMode;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.HttpContext;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.HttpsExchange;
import com.beeico.bixi.api.RequestBody;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ResponseBody;
import com.beeico.bixi.api.ResponseDescriptor;
import com.beeico.bixi.http2.internal.Http2Stream;
import com.beeico.bixi.internal.ExchangeBundle;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.UnaryOperator;

class Http2ExchangeImpl implements HttpsExchange {

  private final HeaderMap response;

  private final InputStream in;

  private OutputStream out;

  private ResponseBody responseBody;

  private RequestBody requestBody;

  private final ExchangeBundle state;

  private final String method;

  private final HttpContext ctx;

  protected final Http2Stream stream;

  private HttpPrincipal principal;

  private int responseCode;

  /**
   * true once the FINAL response headers were sent to the wire; an interim 1xx
   * response does not commit the exchange, so a failure after it can still be
   * answered with 500
   */
  boolean isResponseCommitted() { return finalHeadersSent; }

  /** one-shot guard for the FINAL response; 1xx interim frames stay repeatable */
  private boolean finalHeadersSent;

  public Http2ExchangeImpl(Http2Stream stream, RequestTarget target, String method, HttpContext ctx, HeaderMap request,
      HeaderMap response, InputStream in, OutputStream out) {
    this.response = response;
    this.stream = stream;
    this.in = in;
    this.out = out;
    this.state = new ExchangeBundle(target, request, response);
    this.method = method;
    this.ctx = ctx;
  }

  @Override
  public HeaderMap getRequestHeaders() { return state.requestHeaders(); }

  @Override
  public HeaderMap getResponseHeaders() { return state.responseHeaders(); }

  @Override
  public InputStream getRequestBody() { return in; }

  @Override
  public RequestBody requestBody() {
    RequestBody body = requestBody;
    if (body == null) {
      body = requestBody = RequestBody.of(in, stream.expectedContentLength());
    }
    return body;
  }

  @Override
  public OutputStream getResponseBody() { return out; }

  @Override
  public ResponseBody responseBody() {
    ResponseBody body = responseBody;
    if (body == null) {
      body = responseBody = new Http2ResponseBody();
    }
    return body;
  }

  private final class Http2ResponseBody extends AbstractResponseBody {

    @Override
    protected int currentStatus() {
      return responseCode;
    }

    @Override
    protected void commit(int status, long contentLength) throws IOException {
      commitResponse(status, contentLength);
    }

    @Override
    protected OutputStream outputStream() {
      return out;
    }

    @Override
    public ResponseBody streamed() throws IOException {
      // h2 has no chunked encoding; length 0 keeps END_STREAM open and
      // lets DATA frames carry the body.
      commit(status(), 0);
      return this;
    }

    @Override
    public void sendFile(Path file) throws IOException {
      long len = Files.size(file);
      if (len == 0) {
        // known zero length: Content-length: 0 with END_STREAM on the HEADERS
        // frame, matching the h1 sendFile empty-file answer
        response.setNormalized("Content-length", "0");
        commit(status(), -1);
        return;
      }
      commit(status(), len);
      transferFile(file);
      // END_STREAM must ride on the file body: h2's stream close is normally
      // done by the dispatch finally, but sendFile owns the whole body. The
      // outer exchange also has a close(), so name the body one explicitly.
      super.close();
    }

  }

  @Override
  public RequestTarget target() {
    return state.target();
  }

  @Override
  public String getRequestMethod() { return method; }

  @Override
  public HttpContext getHttpContext() { return ctx; }

  @Override
  public com.beeico.bixi.api.ServerConfig config() {
    return stream.serverConfig();
  }

  @Override
  public void close() {
    stream.close();
  }

  @Override
  public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
    responseBody().status(rCode).length(responseLength);
  }

  void commitResponse(int rCode, long responseLength) throws IOException {
    if (rCode == 101) {
      // RFC 7540 8.1.1: HTTP/2 does not support 101. Sending
      // an interim :status 101 HEADERS frame lets the websocket read
      // loop consume h2 framing as websocket frames - protocol
      // garbage on a wedged connection. reset the stream instead
      throw new java.io.IOException("HTTP/2 does not support 101 Switching Protocols (use RFC 8441 extended CONNECT)");
    }
    ResponseDescriptor responseDescriptor = ResponseDescriptor.of(rCode, responseLength, getRequestMethod(), getProtocol());
    // RFC 9113 8.1: h2 responses must not carry hop-by-hop headers, and a
    // handler-set Connection header names further fields that must go too
    // (the inbound HeaderFieldValidator prohibition does not cover the outbound
    // commit path)
    stripHopByHopHeaders(response);
    // interim response (100/102/103...): h1 supports the documented
    // 1xx-then-final pattern (sentHeaders stays false), h2 must too.
    // consuming the one-shot headersSent latch here would leave
    // the FINAL response silently swallowed - the client gets a
    // 1xx with the body attached. interim frames never END_STREAM
    // (RFC 7540 8.1) and carry no body. 1xx is repeatable until the
    // FINAL response is sent, never afterwards.
    // writeInterimResponseHeaders reads :status from the shared response
    // table, so that one field must be set before the branch.
    if (finalHeadersSent) {
      throw new IOException("headers already sent");
    }
    if (rCode >= 100 && rCode < 200) {
      response.removeNormalized("Content-length");
      response.removeNormalized("Transfer-encoding");
      response.setNormalized(":status", ResponseHeadCache.statusCodeString(rCode));
      stream.writeInterimResponseHeaders();
      return;
    }
    // the one-shot FINAL latch was checked above, before the interim
    // branch: an interim response after a final one is rejected, and a
    // second final send cannot overwrite :status/content-length/Date
    // RFC 9110 8.6: a server MUST NOT send Content-Length with 1xx or
    // 204 (h1 suppresses it for the same codes; the body suppression
    // alone was only half the parity). 205 is body-less too, and a
    // handler-set Transfer-encoding must not survive the commit on any
    // framing the framework owns
    if (responseDescriptor.suppressesContentLength()) {
      response.removeNormalized("Content-length");
      response.removeNormalized("Transfer-encoding");
    } else if (responseDescriptor.bodyMode() == BodyMode.FIXED_LENGTH) {
      response.removeNormalized("Transfer-encoding");
      response.setNormalized("Content-length", ResponseHeadCache.contentLengthString(responseLength));
    } else if (!stream.isHeadRequest()) {
      // no fixed-length body (NO_BODY = explicit -1, STREAMED = 0): the
      // framework owns framing, so a handler-set Content-Length must not
      // survive. h1 parity: -1 is answered with Content-Length: 0 and the
      // streaming (0) form drops the header. HEAD keeps a handler-set
      // Content-Length, which describes the body a GET would have returned.
      if (responseDescriptor.bodyMode() == BodyMode.NO_BODY) {
        response.setNormalized("Content-length", "0");
      } else {
        response.removeNormalized("Content-length");
      }
      response.removeNormalized("Transfer-encoding");
    } else {
      // HEAD: keep a handler-set Content-Length, otherwise mirror the length
      // the GET response would carry so the two response heads agree
      response.removeNormalized("Transfer-encoding");
      if (!response.containsNormalized("Content-length") && responseLength > 0) {
        response.setNormalized("Content-length", ResponseHeadCache.contentLengthString(responseLength));
      }
    }
    // 0: no body, no chunked encoding in h2; -1: no data will be sent,
    // END_STREAM is set via closeStream below
    response.setNormalized(":status", ResponseHeadCache.statusCodeString(rCode));
    // h1/h2 parity: h1 sends Date for every non-1xx response (RFC 9110
    // 6.5.1 SHOULD) and skips informational ones - match that here.
    // HPACK has 'date' in its static table so encoding is cheap
    response.setNormalized("Date", DateHeaderCache.dateAndTime());
    responseCode = rCode;
    finalHeadersSent = true;
    // HEAD/204/304 parity: h1 discards the body and forces no
    // content-length for these; h2 sent raw DATA on a HEAD stream
    boolean noBody = responseDescriptor.suppressesBody() || stream.isHeadRequest();
    if (noBody) {
      responseLength = -1;
    }
    stream.writeResponseHeaders(responseLength == -1 || noBody);
  }

  /**
   * remove the connection-specific header fields from a response about to
   * be committed: the fixed set plus every field named by a handler-set
   * Connection header. removing via put(null) does not shift slots, so the
   * scan stays valid while mutating
   */
  private static void stripHopByHopHeaders(HeaderMap headers) {
    String connectionValue = null;
    for (int slot = headers.nextEntry(0); slot >= 0; slot = headers.nextEntry(slot + 1)) {
      String name = headers.keyAt(slot);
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
      for (String token : connectionValue.split(",")) {
        String named = token.trim();
        if (!named.isEmpty() && !named.equalsIgnoreCase("close") && !named.equalsIgnoreCase("keep-alive")) {
          headers.removeNormalized(HeaderMap.normalize(named));
        }
      }
    }
  }

  private static boolean isHopByHop(String name) {
    return name.equalsIgnoreCase("Connection") || name.equalsIgnoreCase("Keep-alive")
        || name.equalsIgnoreCase("Proxy-connection") || name.equalsIgnoreCase("Transfer-encoding")
        || name.equalsIgnoreCase("Upgrade");
  }

  @Override
  public InetSocketAddress getRemoteAddress() { return stream.getRemoteAddress(); }

  @Override
  public InetSocketAddress getLocalAddress() { return stream.getLocalAddress(); }

  @Override
  public int getResponseCode() { return responseCode; }

  @Override
  public String getProtocol() { return "HTTP/2"; }

  @Override
  public AttributeStore attributes() {
    return state.attributes();
  }

  @Override
  public void wrapResponseBody(UnaryOperator<OutputStream> wrapper) {
    out = wrapper.apply(out);
  }

  @Override
  public HttpPrincipal getPrincipal() { return principal; }

  @Override
  public SSLSession getSSLSession() { return stream.getSSLSession(); }

  @Override
  public void setPrincipal(HttpPrincipal p) { principal = p; }

}
