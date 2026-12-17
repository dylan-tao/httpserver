package com.beeico.httpserver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.UnaryOperator;
import javax.net.ssl.SSLSession;
import com.beeico.httpserver.api.AttributeStore;
import com.beeico.httpserver.api.BodyMode;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpPrincipal;
import com.beeico.httpserver.api.HttpsExchange;
import com.beeico.httpserver.api.RequestBody;
import com.beeico.httpserver.api.RequestTarget;
import com.beeico.httpserver.api.Response;
import com.beeico.httpserver.api.ResponseBody;
import com.beeico.httpserver.http2.internal.Http2Stream;
import com.beeico.httpserver.internal.ExchangeState;

class Http2ExchangeImpl implements HttpsExchange {

  private final HeaderMap response;

  private final InputStream in;

  private OutputStream out;

  private ResponseBody responseBody;

  private RequestBody requestBody;

  private final ExchangeState state;

  private final String method;

  private final HttpContext ctx;

  protected final Http2Stream stream;

  private HttpPrincipal principal;

  private int responseCode;

  /** one-shot guard for the FINAL response; 1xx interim frames stay repeatable */
  private boolean finalHeadersSent;

  public Http2ExchangeImpl(Http2Stream stream, RequestTarget target, String method, HttpContext ctx, HeaderMap request,
      HeaderMap response, InputStream in, OutputStream out) {
    this.response = response;
    this.stream = stream;
    this.in = in;
    this.out = out;
    this.state = new ExchangeState(target, request, response);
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

  private final class Http2ResponseBody implements ResponseBody {

    private int pendingStatus = -1;

    @Override
    public ResponseBody status(int status) {
      if (status < 100 || status > 599) {
        throw new IllegalArgumentException("invalid response status: " + status);
      }
      pendingStatus = status;
      return this;
    }

    private int status() {
      return pendingStatus >= 100 ? pendingStatus : (responseCode >= 200 ? responseCode : 200);
    }

    @Override
    public ResponseBody length(long contentLength) throws IOException {
      commitResponse(status(), contentLength);
      return this;
    }

    @Override
    public ResponseBody streamed() throws IOException {
      // h2 has no Content-Length and no chunked encoding; length 0 keeps
      // END_STREAM open and lets DATA frames carry the body.
      commitResponse(status(), 0);
      return this;
    }

    @Override
    public ResponseBody noBody() throws IOException {
      commitResponse(status(), -1);
      return this;
    }

    @Override
    public ResponseBody chunked() throws IOException {
      return streamed();
    }

    @Override
    public void write(ByteBuffer[] buffers) throws IOException {
      ResponseBody.writeBuffers(out, buffers);
    }

    @Override
    public void sendFile(Path file) throws IOException {
      long len = Files.size(file);
      commitResponse(status(), len);
      try (InputStream in = Files.newInputStream(file)) {
        in.transferTo(out);
      }
    }

    @Override
    public OutputStream asOutputStream() {
      return out;
    }

    @Override
    public void close() throws IOException {
      out.close();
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
  public void close() {
    stream.close();
  }

  @Override
  public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
    responseBody().status(rCode).length(responseLength);
  }

  void commitResponse(int rCode, long responseLength) throws IOException {
    if (rCode == 101) {
      // RFC 7540 8.1.1: HTTP/2 does not support 101. the old code sent
      // an interim :status 101 HEADERS frame and the websocket read
      // loop then consumed h2 framing as websocket frames - protocol
      // garbage on a wedged connection. reset the stream instead
      throw new java.io.IOException("HTTP/2 does not support 101 Switching Protocols (use RFC 8441 extended CONNECT)");
    }
    Response responseDescriptor = Response.of(rCode, responseLength, getRequestMethod(), getProtocol());
    // interim response (100/102/103...): h1 supports the documented
    // 1xx-then-final pattern (sentHeaders stays false), h2 must too.
    // the old path consumed the one-shot headersSent latch here, so
    // the FINAL response was silently swallowed - the client got a
    // 1xx with the body attached. interim frames never END_STREAM
    // (RFC 7540 8.1) and carry no body. 1xx stays repeatable even after
    // the FINAL response, so this branch precedes the one-shot guard.
    // writeInterimResponseHeaders reads :status from the shared response
    // table, so that one field must be set before the branch.
    if (rCode >= 100 && rCode < 200) {
      response.setNormalized(":status", ExchangeImpl.statusCodeString(rCode));
      stream.writeInterimResponseHeaders();
      return;
    }
    // guard the one-shot FINAL latch BEFORE touching the shared response
    // HeaderMap: a rejected second send must not leave :status/content-length
    // /Date overwritten with the discarded response's values.
    // h1 throws IOException on a second final sendResponseHeaders; h2's
    // one-shot CAS silently no-op'd, losing the new status/headers. match h1
    if (finalHeadersSent) {
      throw new IOException("headers already sent");
    }
    // RFC 9110 8.6: a server MUST NOT send Content-Length with 1xx or
    // 204 (h1 suppresses it for the same codes; the body suppression
    // alone was only half the parity)
    if (responseDescriptor.bodyMode() == BodyMode.FIXED_LENGTH && !responseDescriptor.suppressesContentLength()) {
      response.setNormalized("Content-length", ExchangeImpl.contentLengthString(responseLength));
    }
    // 0: no body, no chunked encoding in h2; -1: no data will be sent,
    // END_STREAM is set via closeStream below
    response.setNormalized(":status", ExchangeImpl.statusCodeString(rCode));
    // h1/h2 parity: h1 sends Date for every non-1xx response (RFC 9110
    // 6.5.1 SHOULD) and skips informational ones - match that here.
    // HPACK has 'date' in its static table so encoding is cheap
    response.setNormalized("Date", CachedClock.dateAndTime());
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

  @Override
  public InetSocketAddress getRemoteAddress() { return stream.getRemoteAddress(); }

  @Override
  public InetSocketAddress getLocalAddress() { return stream.getLocalAddress(); }

  @Override
  public int getResponseCode() { return responseCode; }

  @Override
  public String getProtocol() { return "HTTP/2"; }

  @Override
  public Object getAttribute(String name) {
    return ctx.getAttributes().get(name);
  }

  @Override
  public void setAttribute(String name, Object value) {
    // h1 parity: a null value REMOVES the attribute; the attributes map
    // is a ConcurrentHashMap, whose put(name, null) throws NPE
    if (value == null) {
      ctx.getAttributes().remove(name);
    } else {
      ctx.getAttributes().put(name, value);
    }
  }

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
