package com.beeico.bixi;

import com.beeico.bixi.api.AbstractResponseBody;
import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.BodyMode;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpPrincipal;
import com.beeico.bixi.api.HttpsExchange;
import com.beeico.bixi.api.RequestBody;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ResponseBody;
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

/** Http2ExchangeImpl. */
class Http2ExchangeImpl implements HttpsExchange {

  /** CONTENT_LENGTH. */
  private static final String CONTENT_LENGTH = "Content-length";

  /** TRANSFER_ENCODING. */
  private static final String TRANSFER_ENCODING = "Transfer-encoding";

  /** response. */
  private final HeaderMap response;

  /** in. */
  private final InputStream in;

  /** out. */
  private OutputStream out;

  /** responseBody. */
  private ResponseBody responseBody;

  /** requestBody. */
  private RequestBody requestBody;

  /** state. */
  private final ExchangeBundle state;

  /** method. */
  private final String method;

  /** ctx. */
  private final AbstractHttpContext ctx;

  /** stream. */
  protected final Http2Stream stream;

  /** principal. */
  private HttpPrincipal principal;

  /** responseCode. */
  private int responseCode;

  /** one-shot guard for the FINAL response; 1xx interim frames stay repeatable */
  private boolean finalHeadersSent;

  /**
   * true once the FINAL response headers were sent to the wire; an interim 1xx
   * response does not commit the exchange, so a failure after it can still be
   * answered with 500
   */
  boolean isResponseCommitted() { return finalHeadersSent; }

  /** Http2ExchangeImpl. */
  public Http2ExchangeImpl(final Http2Stream stream, final ExchangeBundle state, final String method,
      final AbstractHttpContext ctx, final InputStream in, final OutputStream out) {
    this.response = state.responseHeaders();
    this.stream = stream;
    this.in = in;
    this.out = out;
    this.state = state;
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

  /** Http2ResponseBody. */
  private final class Http2ResponseBody extends AbstractResponseBody {

    @Override
    protected int currentStatus() {
      return responseCode;
    }

    @Override
    protected void commit(final int status, final long contentLength) throws IOException {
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
    public void sendFile(final Path file) throws IOException {
      final long len = Files.size(file);
      if (len == 0) {
        // known zero length: Content-length: 0 with END_STREAM on the HEADERS
        // frame, matching the h1 sendFile empty-file answer
        response.setNormalized(CONTENT_LENGTH, "0");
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
  public AbstractHttpContext getHttpContext() { return ctx; }

  @Override
  public com.beeico.bixi.api.ServerConfig config() {
    return stream.serverConfig();
  }

  @Override
  public void close() {
    stream.close();
  }

  @Override
  public void sendResponseHeaders(final int rCode, final long responseLength) throws IOException {
    responseBody().status(rCode).length(responseLength);
  }

  void commitResponse(final int rCode, long responseLength) throws IOException {
    if (rCode == 101) {
      // RFC 7540 8.1.1: HTTP/2 does not support 101. Sending
      // an interim :status 101 HEADERS frame lets the websocket read
      // loop consume h2 framing as websocket frames - protocol
      // garbage on a wedged connection. reset the stream instead
      throw new java.io.IOException("HTTP/2 does not support 101 Switching Protocols (use RFC 8441 extended CONNECT)");
    }
    final ResponseHeadPlan plan = ResponseHeadPlan.of(rCode, responseLength, getRequestMethod(), getProtocol());
    // RFC 9113 8.1: h2 responses must not carry hop-by-hop headers, and a
    // handler-set Connection header names further fields that must go too
    // (the inbound HeaderFieldValidator prohibition does not cover the outbound
    // commit path)
    ResponseHeadPlan.stripHopByHopResponseHeaders(response);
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
    if (plan.informational) {
      plan.removeBodylessFramingHeaders(response);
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
    applyFramingHeaders(plan, responseLength);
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
    final boolean noBody = plan.suppressBody || plan.head;
    if (noBody) {
      responseLength = -1;
    }
    stream.writeResponseHeaders(responseLength == -1);
  }

  /**
   * framing headers of the FINAL response: h2 owns Transfer-Encoding (never sent) and decides
   * whether a handler-set Content-Length survives the commit.
   */
  private void applyFramingHeaders(final ResponseHeadPlan plan, final long contentLength) {
    if (plan.suppressContentLength) {
      plan.removeBodylessFramingHeaders(response);
      return;
    }
    response.removeNormalized(TRANSFER_ENCODING);
    if (plan.bodyMode() == BodyMode.FIXED_LENGTH) {
      response.setNormalized(CONTENT_LENGTH, ResponseHeadCache.contentLengthString(contentLength));
      return;
    }
    if (plan.head) {
      // HEAD: keep a handler-set Content-Length, otherwise mirror the length
      // the GET response would carry so the two response heads agree
      if (!response.containsNormalized(CONTENT_LENGTH) && contentLength > 0) {
        response.setNormalized(CONTENT_LENGTH, ResponseHeadCache.contentLengthString(contentLength));
      }
      return;
    }
    // no fixed-length body (NO_BODY = explicit -1, STREAMED = 0): the
    // framework owns framing, so a handler-set Content-Length must not
    // survive. h1 parity: -1 is answered with Content-Length: 0 and the
    // streaming (0) form drops the header
    if (plan.bodyMode() == BodyMode.NO_BODY) {
      response.setNormalized(CONTENT_LENGTH, "0");
    } else {
      response.removeNormalized(CONTENT_LENGTH);
    }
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
  public void wrapResponseBody(final UnaryOperator<OutputStream> wrapper) {
    out = wrapper.apply(out);
  }

  @Override
  public HttpPrincipal getPrincipal() { return principal; }

  @Override
  public SSLSession getSSLSession() { return stream.getSSLSession(); }

  @Override
  public void setPrincipal(final HttpPrincipal p) { principal = p; }

}
