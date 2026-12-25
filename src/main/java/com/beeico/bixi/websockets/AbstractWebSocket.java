package com.beeico.bixi.websockets;

/*
 * #%L
 * NanoHttpd-Websocket
 * %%
 * Copyright (C) 2012 - 2016 nanohttpd
 * %%
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the nanohttpd nor the names of its contributors
 *    may be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
 * LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE
 * OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.ServerConfig;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.util.LinkedList;
import java.util.List;
import java.util.TimerTask;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.TRACE;

/**
 * Server-side AbstractWebSocket session: frame read loop, fragment reassembly, ping/pong handling and the close handshake.
 */
public abstract class AbstractWebSocket {

  /**
   * Logger shared with subclasses.
   */
  protected final System.Logger logger = System.getLogger("com.beeico.bixi.websockets");

  /** in. */
  private final InputStream in;

  /** out. */
  private final OutputStream out;

  /** continuousOpCode. */
  private OpCode continuousOpCode;

  /** continuousFrames. */
  private final List<WebSocketFrame> continuousFrames = new LinkedList<>();

  /**
   * running total of the current fragmented message's payload bytes:
   * maintained incrementally as fragments arrive - re-summing the whole
   * fragment list per fragment would make a message O(n^2)
   */
  private long continuousBytes;

  /**
   * cap on the number of fragments aggregated into one message: the byte cap
   * alone bounds the payload
   * but not the object count - a 1-byte x 4M-fragment flood stays under the
   * 4MB byte cap while retaining ~330MB of WebSocketFrame objects on one
   * connection. the count cap is DERIVED, not fixed: a fixed 1024 would reject
   * legitimate fine-grained fragmenting (a 4MB message in 2KB fragments is
   * 2048 frames and trips at ~2MB). the flood bound only needs the
   * product of count x minimum-fragment-size to exceed the byte cap, so
   * the count cap is {@code maxMessageSize / MIN_FRAGMENT_BYTES} (a
   * fragment smaller than this is 99% overhead - the flood shape itself),
   * floored at 1024 and capped at 1M
   */
  private static final int MIN_FRAGMENT_BYTES = 64;

  /** ABS_MAX_FRAGMENTS. */
  private static final int ABS_MAX_FRAGMENTS = 1024 * 1024;

  /** package-private: AbstractBufferedWebSocket's send guard reads it */
  volatile WebSocketState state;

  /** shared daemon timer for the close-handshake watchdog (RFC 6455 8.1) */
  private static final java.util.Timer CLOSE_WATCHDOG = new java.util.Timer("beeico-bixi-ws-close", true);

  /** watchdog retry period when the lock is contended by a stalled write */
  private static final long WATCHDOG_RETRY_MILLIS = 1_000;

  /** pendingClose. */
  private volatile CloseInfo pendingClose;

  /**
   * serializes frame writes AND the close transition: a user-thread send
   * must not interleave with the read thread's close (garbled tail frames),
   * and only one thread may transition to CLOSED and invoke onClose. a
   * ReentrantLock, NOT a synchronized monitor: close does blocking IO while
   * holding it, which would pin a virtual thread's carrier (JEP 444)
   */
  final Lock lock = new ReentrantLock();

  /** uri. */
  private final URI uri;

  /**
   * Effective configuration of the server that owns this session.
   */
  protected final com.beeico.bixi.api.ServerConfig config;

  /**
   * the fragment cap for one server's config. There is no no-arg form: the cap is derived from
   * {@code webSocket.maxMessageSize}, which is a per-server setting, so a caller that wants the number
   * hands over the config it is running - which is what {@link #checkFragmentCount()} does. The
   * fragment-limit regression test passes the same config its server was built from.
   */
  static int maxFragments(final ServerConfig config) {
    final long derived = (long) Math.ceil(config.getWebSocketMaxMessageSize() / (double) MIN_FRAGMENT_BYTES);
    return Math.clamp(derived, 1024, ABS_MAX_FRAGMENTS);
  }

  /**
   * null or a code that may legally be SENT in a Close frame: 1005/1006/
   * 1015 and the unassigned 1016-2999 MUST NOT appear on the wire (RFC
   * 6455 7.4.1) - they are answered codeless instead
   */
  static CloseCode sanitizeCloseCode(final CloseCode code) {
    if (code == null) {
      return null;
    }
    final int v = code.getValue();
    if (v == 1005 || v == 1006 || v == 1015 || (v >= 1016 && v < 3000)) {
      return null;
    }
    return code;
  }

  /**
   * close info recorded when the closing handshake begins, so the read
   * loop exit can surface the real code instead of a generic 1011.
   * recorded = true whenever info was recorded (locally or from a remote
   * close frame): an application-defined 3xxx/4xxx close code has no
   * CloseCode mapping (code = null) and must still not be reported as 1011
   */
  private record CloseInfo(CloseCode code, String reason, boolean initiatedByRemote, boolean recorded) {}

  /**
   * Creates a session over an upgraded exchange.
   * @param exchange the upgraded exchange
   */
  protected AbstractWebSocket(final HttpExchange exchange) {
    this.config = exchange.config();
    this.uri = exchange.target().toURI();

    logger.log(INFO, "connecting websocket {0}", uri);

    this.state = WebSocketState.CONNECTING;
    this.in = exchange.getRequestBody();
    this.out = exchange.getResponseBody();
  }

  /**
   * true until the close handshake completes
   * @return {@code true} while the session is open
   */
  public boolean isOpen() { return state == WebSocketState.OPEN; }

  /**
   * Called once the handshake completed and the read loop starts.
   * @throws WebSocketException to fail the session before it opens
   */
  protected void onOpen() throws WebSocketException { /* no-op */ }

  /**
   * Terminal callback, invoked exactly once when the session closes.
   * <p>{@code code}/{@code reason} report the effective closure: a locally
   * initiated close keeps its own code and reason; a peer-initiated close
   * reports the validated peer code; protocol failures report the sanitized
   * code (1002 for an illegal close code or frame format, 1007 for invalid
   * UTF-8, 1009 for an oversized message) and never echo a reserved/illegal
   * peer code back. {@code initiatedByRemote} is true only when the close
   * handshake was started by the peer's valid Close frame.
   * <p>{@link #close(CloseCode, String)} is idempotent: a second call after
   * the close started is a no-op and does not fire this callback again.
   * @param code the effective close code
   * @param reason the close reason
   * @param initiatedByRemote {@code true} when the peer started the close handshake
   */
  protected abstract void onClose(CloseCode code, String reason, boolean initiatedByRemote);

  /**
   * Called for each complete (possibly reassembled) data message.
   * @param message the received text or binary frame
   * @throws WebSocketException to fail the connection with a close code
   */
  protected abstract void onMessage(WebSocketFrame message) throws WebSocketException;

  /**
   * called when a pong frame arrives. rarely needed: the framework
   * answers pings automatically; override only for keepalive monitoring
   * @param pong the received pong frame
   * @throws WebSocketException to fail the connection
   */
  protected void onPong(WebSocketFrame pong) throws WebSocketException {
    // no-op by default
  }

  /**
   * Receives I/O failures from the read loop; the default logs at TRACE.
   * @param exception the failure
   */
  protected void onException(final IOException exception) {
    if (state != WebSocketState.CLOSING && state != WebSocketState.CLOSED) {
      logger.log(TRACE, "exception on websocket", exception);
    }
  }

  /**
   * Called for every frame read from the wire before dispatch.
   * @param frame the received frame
   */
  protected void onFrameReceived(final WebSocketFrame frame) {
    if (logger.isLoggable(TRACE)) {
      logger.log(TRACE, "frame received: {0}", frame);
    }
  }

  /**
   * Debug method. <b>Do not Override unless for debug purposes!</b><br>
   * This method is called before actually sending the frame.
   * @param frame
   *          The sent AbstractWebSocket Frame.
   */
  protected void onFrameSent(final WebSocketFrame frame) {
    if (logger.isLoggable(TRACE)) {
      logger.log(TRACE, "frame sent: {0}", frame);
    }
  }

  /**
   * initiate (or acknowledge) the close handshake: sends a Close frame
   * with the given code and reason; the connection fully closes once the
   * peer echoes (or the watchdog set by webSocket.closeHandshakeTimeout
   * forces it). safe to call more than once - only the first call has an
   * effect. the 3-arg variant is internal: initiatedByRemote is a fact
   * the framework tracks, not a parameter for the caller to guess
   * @param code the close code to send
   * @param reason the close reason, may be {@code null}
   * @throws java.io.IOException if the close frame cannot be sent
   */
  public void close(final CloseCode code, final String reason) throws IOException {
    close(code, reason, false);
  }

  void close(final CloseCode code, final String reason, final boolean initiatedByRemote) throws IOException {
    logger.log(INFO, "closing websocket {0}", uri);
    final CloseFrame closeFrame;
    lock.lock();
    try {
      if (this.state == WebSocketState.CLOSED) {
        // already fully closed: overwriting the state to CLOSING
        // below would let the subsequent doClose re-fire onClose
        return;
      }
      final WebSocketState oldState = this.state;
      if (oldState == WebSocketState.CONNECTING) {
        // a close requested between the 101 and the read loop (session cap,
        // revoked auth) must not be dropped on the floor: readWebsocket only
        // bails out on state != CONNECTING, so leaving the state in
        // CONNECTING here would let the refused session come up OPEN without
        // onClose. record it and mark CLOSING - readWebsocket's finally then completes
        // the close (onClose plus AbstractBufferedWebSocket's drain teardown). no Close
        // frame is queued: the handshake failed from the app's point of view,
        // and RFC 6455 7.1.1 permits dropping the connection without one
        this.state = WebSocketState.CLOSING;
        pendingClose = new CloseInfo(code, reason, initiatedByRemote, true);
        return;
      }
      if (oldState != WebSocketState.OPEN) {
        // only the first close() has an effect. a second call while
        // CLOSING must not force doClose(): the close echo is still in
        // flight and doClose() would drop queued frames + onClose state.
        return;
      }
      this.state = WebSocketState.CLOSING;
      // record the close info: after the closing handshake completes
      // (or the peer disappears) the read loop exits and must surface
      // this code, not a generic internal error
      pendingClose = new CloseInfo(code, reason, initiatedByRemote, true);
      // a code that MUST NOT be sent (RFC 6455 7.4.1: 1005/1006/
      // 1015 and the unassigned 1016-2999) is answered with a
      // codeless close instead of being echoed onto the wire
      final CloseCode sendable = sanitizeCloseCode(code);
      closeFrame = sendable == null ? new CloseFrame(null, null) : new CloseFrame(sendable, reason);
    } finally {
      lock.unlock();
    }
    // schedule BEFORE the send: a buffered queue whose drain is stalled on
    // a full queue must still be bounded by the close-handshake timeout
    scheduleCloseWatchdog(config.getWebSocketCloseHandshakeTimeout());
    // outside the lock: AbstractBufferedWebSocket's sendFrame may wait for queue
    // space, while the drain task needs this lock to write each frame.
    // holding it here deadlocked close() against the drain thread. if the
    // close frame cannot be queued the IOException propagates; the watchdog
    // above still bounds how long the read loop waits for an echo that may
    // never come
    sendFrame(closeFrame);
  }

  /**
   * subclass hook invoked under the lock before a forced close (the
   * watchdog path): stop background tasks that would otherwise outlive the
   * websocket. the default is a no-op
   */
  void prepareForcedClose() { /* no-op */ }

  /**
   * the close-handshake watchdog (RFC 6455 8.1): force the connection
   * down when the peer withholds the close echo. a FRESH TimerTask per
   * (re)schedule: java.util.Timer requires the VIRGIN state, so
   * rescheduling the executing task always throws IllegalStateException -
   * the first version of the retry swallowed that and the watchdog stayed
   * one-shot, silently no-oping exactly when a stalled write held the
   * lock. the state check bounds the retry loop: once CLOSED, it stops
   */
  private void scheduleCloseWatchdog(final long delayMillis) {
    CLOSE_WATCHDOG.schedule(new TimerTask() {

      @Override
      public void run() {
        // isolation for the ONE shared timer thread: (a) a user
        // onClose callback throwing anything but InterruptedException
        // PERMANENTLY kills a java.util.Timer (its mainLoop catches
        // only IE); (b) a stalled socket write can hold AbstractWebSocket.lock
        // for the TCP timeout - tryLock so one stuck connection
        // cannot queue every other websocket's watchdog behind it
        try {
          if (state != WebSocketState.CLOSING) {
            return;
          }
          // NOTE: the watchdog calls doCloseLocked DIRECTLY - it must
          // bypass the AbstractBufferedWebSocket.doClose override, whose
          // future.get(webSocket.drainTimeout) would stall the shared
          // watchdog Timer behind
          // every wedged socket. this bypass is an invariant: routing the
          // watchdog through doClose for "uniformity" reintroduces that
          // stall (the pill still reaches the drain via the
          // prepareForcedClose hook inside doCloseLocked)
          if (!lock.tryLock()) {
            scheduleCloseWatchdog(WATCHDOG_RETRY_MILLIS);
            return;
          }
          try {
            if (state == WebSocketState.CLOSING) {
              doCloseLocked(CloseCode.ABNORMAL_CLOSURE, "close handshake timed out", false);
            }
          } finally {
            lock.unlock();
          }
        } catch (Throwable t) {
          logger.log(System.Logger.Level.DEBUG, "close watchdog failed", t);
        }
      }

    }, delayMillis);
  }

  void doClose(final CloseCode code, final String reason, final boolean initiatedByRemote) {
    lock.lock();
    try {
      doCloseLocked(code, reason, initiatedByRemote);
    } finally {
      lock.unlock();
    }
  }

  /**
   * the lock-held body of doClose, callable with the lock already held
   * (the watchdog's tryLock path)
   */
  private void doCloseLocked(final CloseCode code, final String reason, final boolean initiatedByRemote) {
    if (this.state == WebSocketState.CLOSED) {
      return;
    }
    // subclass hook (AbstractBufferedWebSocket's poison pill): the forced-close
    // path must stop the drain task too, or it stays parked in
    // queue.take() forever - one leaked virtual thread per occurrence.
    // runs UNDER the lock and must not block
    prepareForcedClose();
    if (this.in != null) {
      try {
        this.in.close();
      } catch (IOException expected) {
        // forced close: stream errors are expected
      }
    }
    if (this.out != null) {
      try {
        this.out.close();
      } catch (IOException expected) {
        // forced close: stream errors are expected
      }
    }
    this.state = WebSocketState.CLOSED;
    // subclass hook AFTER the CLOSED store: AbstractBufferedWebSocket's drain task
    // is on its way out by now, so frames stranded between sendFrame's
    // CLOSED check and its enqueue have no consumer left - their queue
    // accounting must be reclaimed here. runs under
    // the lock; the default is a no-op
    afterClosed();
    onClose(code, reason, initiatedByRemote);
  }

  /**
   * subclass hook invoked under the lock immediately after the once-only
   * CLOSED transition: last-chance cleanup for resources whose owners may
   * still be racing with the close. the default is a no-op
   */
  void afterClosed() { /* no-op */ }

  // --------------------------------IO--------------------------------------

  private void handleCloseFrame(final WebSocketFrame frame) throws IOException {
    final CloseFrameFields fields = parseCloseFrame(frame);
    CloseCode code = fields.code();
    String reason = fields.reason();
    final int rawCode = fields.rawCode();
    // a received code that can never legally appear on the wire (RFC 6455
    // 7.4.1: 1005/1006/1015 and the unassigned 1016-2999) is a protocol
    // violation: answer with 1002, not a codeless close. the RAW wire
    // value decides - the enum mapping is null for every unmapped value,
    // which cannot distinguish an illegal code from a legal private-use
    // one (3000-4999, which surface codeless by the tested design)
    if (isIllegalCloseCode(rawCode)) {
      code = CloseCode.PROTOCOL_ERROR;
      reason = "invalid close code in close frame";
    }
    // read the state under the lock: an unlocked check can act on
    // a stale OPEN while a user thread is already CLOSING, mislabeling
    // the close initiator and letting the remote's code win
    final boolean peerAnswering = isPeerAnsweringClose();
    logger.log(TRACE, "handleCloseFrame: {0}, code={1}, reason={2}, closing {3}", uri, code, reason, peerAnswering);
    if (peerAnswering) {
      // answering MY requested close: the locally recorded code/reason are
      // authoritative, not the peer's echo. a peer may legally answer with a
      // codeless close (RFC 6455 5.5.1) or a different code; reporting that
      // would overwrite what the application asked close() to report in
      // onClose. fall back to the echo only if nothing was recorded
      final CloseInfo recorded = pendingClose;
      doClose(recorded != null && recorded.recorded() ? recorded.code() : code,
          recorded != null && recorded.recorded() ? recorded.reason() : reason, false);
    } else {
      close(code, reason, true);
    }
  }

  private record CloseFrameFields(CloseCode code, String reason, int rawCode) {}

  private static CloseFrameFields parseCloseFrame(final WebSocketFrame frame) {
    if (!(frame instanceof CloseFrame close)) {
      return new CloseFrameFields(CloseCode.NORMAL_CLOSURE, "", -1);
    }
    final CloseCode reported = close.getCloseCode();
    final int rawCode = close.getRawCode();
    // an empty close frame carries no status: normalize to 1000. an
    // unmapped application code (3xxx/4xxx) keeps null so onClose reports
    // the real raw-code surface instead of fabricating NORMAL_CLOSURE
    final CloseCode code = reported == null && rawCode < 0 ? CloseCode.NORMAL_CLOSURE : reported;
    final String reportedReason = close.getCloseReason();
    return new CloseFrameFields(code, reportedReason == null ? "" : reportedReason, rawCode);
  }

  private boolean isPeerAnsweringClose() {
    lock.lock();
    try {
      return this.state == WebSocketState.CLOSING;
    } finally {
      lock.unlock();
    }
  }

  private static boolean isIllegalCloseCode(final int rawCode) {
    // -1 is a codeless close (legal); RFC 6455 5.5.1 reserves the whole
    // 1000-4999 range, so anything outside it - 0-999 and 5000+ included -
    // is no status at all and must fail the connection with 1002
    return rawCode >= 0 && (rawCode < 1000 || rawCode > 4999 || rawCode == 1004 || rawCode == 1005 || rawCode == 1006
        || rawCode == 1015 || (rawCode >= 1016 && rawCode < 3000));
  }

  private void handleFrameFragment(final WebSocketFrame frame) throws IOException {
    final boolean isFirstFragment = frame.getOpCode() != OpCode.CONTINUATION;
    if (isFirstFragment) {
      // First
      if (this.continuousOpCode != null) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Previous continuous frame sequence not completed.");
      }
      checkMessageSize(frame);
      this.continuousOpCode = frame.getOpCode();
      this.continuousFrames.clear();
      this.continuousBytes = frame.getBinaryPayload().length;
      this.continuousFrames.add(frame);
    } else if (frame.isFin()) {
      // Last
      if (this.continuousOpCode == null) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Continuous frame sequence was not started.");
      }
      checkFragmentCount();
      checkMessageSize(frame);
      this.continuousBytes += frame.getBinaryPayload().length;
      this.continuousFrames.add(frame);
      final WebSocketFrame message = new WebSocketFrame(this.continuousOpCode, this.continuousFrames);
      if (this.continuousOpCode == OpCode.TEXT) {
        // validate the WHOLE message (RFC 6455 5.6, 8.2): per-fragment
        // validation would reject a legal code point split across
        // fragments, and continuation frames were not validated at all
        try {
          WebSocketFrame.binary2Text(message.getBinaryPayload());
        } catch (CharacterCodingException e) {
          throw new WebSocketException(CloseCode.INVALID_FRAME_PAYLOAD_DATA, "invalid UTF-8 in fragmented text message", e);
        }
      }
      onMessage(message);
      this.continuousOpCode = null;
      this.continuousFrames.clear();
      this.continuousBytes = 0;
    } else if (this.continuousOpCode == null) {
      // Unexpected
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Continuous frame sequence was not started.");
    } else {
      // Intermediate
      checkFragmentCount();
      checkMessageSize(frame);
      this.continuousBytes += frame.getBinaryPayload().length;
      this.continuousFrames.add(frame);
    }
  }

  /** reject a fragment flood: see {@link #maxFragments(ServerConfig)} */
  private void checkFragmentCount() throws WebSocketException {
    final int limit = maxFragments(config);
    if (continuousFrames.size() >= limit) {
      throw new WebSocketException(CloseCode.MESSAGE_TOO_BIG, "fragmented message exceeds " + limit + " fragments");
    }
  }

  /** reject a fragmented message whose total size exceeds the configured maximum */
  private void checkMessageSize(final WebSocketFrame frame) throws WebSocketException {
    final long max = config.getWebSocketMaxMessageSize();
    if (continuousBytes + frame.getBinaryPayload().length > max) {
      throw new WebSocketException(CloseCode.MESSAGE_TOO_BIG, "aggregated message exceeds " + max + " bytes");
    }
  }

  private void handleWebsocketFrame(final WebSocketFrame frame) throws IOException {
    onFrameReceived(frame);
    if (frame.getOpCode() == OpCode.CLOSE) {
      handleCloseFrame(frame);
    } else if (frame.getOpCode() == OpCode.PING) {
      sendFrame(new WebSocketFrame(OpCode.PONG, true, frame.getBinaryPayload()));
    } else if (frame.getOpCode() == OpCode.PONG) {
      onPong(frame);
    } else if (!frame.isFin() || frame.getOpCode() == OpCode.CONTINUATION) {
      handleFrameFragment(frame);
    } else if (this.continuousOpCode != null) {
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Continuous frame sequence not completed.");
    } else if (frame.getOpCode() == OpCode.TEXT || frame.getOpCode() == OpCode.BINARY) {
      // a single unfragmented frame skips handleFrameFragment entirely, so
      // its message-size check must be repeated here: with a configured
      // message cap below the frame cap, one big frame would bypass the
      // message-size enforcement
      checkMessageSize(frame);
      onMessage(frame);
    } else {
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Non control or continuous frame expected.");
    }
  }

  // --------------------------------Close-----------------------------------

  /**
   * send a Ping control frame; the peer is expected to answer with a
   * Pong carrying the same payload (delivered to onPong)
   * @param payload ping payload, at most 125 bytes
   * @throws java.io.IOException if the frame cannot be sent
   */
  public void ping(final byte[] payload) throws IOException {
    sendFrame(new WebSocketFrame(OpCode.PING, true, payload));
  }

  void readWebsocket() {
    try {
      // this is the state write that races a user-thread close(): close()
      // running before the read loop started completes the whole close
      // (CLOSED + onClose), and writing OPEN here unconditionally would
      // resurrect the connection - isOpen() true on a dead
      // socket, onOpen firing after onClose. guard the transition and
      // bail out when the websocket was closed in the meantime
      lock.lock();
      try {
        if (state != WebSocketState.CONNECTING) {
          return;
        }
        state = WebSocketState.OPEN;
      } finally {
        lock.unlock();
      }
      logger.log(DEBUG, "websocket open {0}", uri);
      onOpen();
      while (this.state == WebSocketState.OPEN) {
        final WebSocketFrame frame = WebSocketFrame.read(in, config);
        if (!frame.wasClientMasked()) {
          // all client-to-server frames must be masked (RFC 6455 5.1).
          // wasClientMasked, not isMasked: a received frame's key is
          // cleared after unmasking so an echoing handler cannot
          // re-mask the payload, but the wire fact must stay
          throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "client frames must be masked");
        }
        handleWebsocketFrame(frame);
      }
    } catch (EOFException e) {
      onException(e);
      doClose(CloseCode.ABNORMAL_CLOSURE, e.toString(), false);
    } catch (CharacterCodingException e) {
      onException(e);
      if (this.state != WebSocketState.CLOSING) {
        closeAfterProtocolError(CloseCode.INVALID_FRAME_PAYLOAD_DATA, e.toString());
      }
    } catch (IOException e) {
      onException(e);
      if (this.state != WebSocketState.CLOSING) {
        if (e instanceof WebSocketException wse) {
          closeAfterProtocolError(wse.getCode(), wse.getReason());
        } else {
          doClose(CloseCode.ABNORMAL_CLOSURE, e.toString(), false);
        }
      }
      // an refused send against the closing handshake (or a read error
      // after close() began) must NOT force doClose here: that would
      // overwrite the recorded close code with ABNORMAL_CLOSURE. exiting
      // the loop lets the finally complete the handshake's own close info
    } finally {
      completeReadLoop();
    }
  }

  private void completeReadLoop() {
    if (this.state == WebSocketState.CLOSING && pendingClose != null && pendingClose.recorded()) {
      // the closing handshake began (locally or remotely) but did not
      // complete - surface the recorded close code and reason. the code
      // is null for application-defined 3xxx/4xxx codes (no CloseCode
      // mapping), but the reason and initiator are the real ones
      doClose(pendingClose.code(), pendingClose.reason(), pendingClose.initiatedByRemote());
    } else if (this.state != WebSocketState.CLOSED) {
      doClose(CloseCode.INTERNAL_SERVER_ERROR, "Handler terminated without closing the connection.", false);
    }
    logger.log(TRACE, "readWebsocket() exiting {0}", uri);
  }

  /**
   * send a complete binary message (one unfragmented frame)
   * @param payload binary payload, copied defensively
   * @throws java.io.IOException if the frame cannot be sent
   */
  public void send(final byte[] payload) throws IOException {
    sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
  }

  /**
   * send a complete UTF-8 text message (one unfragmented frame)
   * @param payload UTF-8 text payload
   * @throws java.io.IOException if the frame cannot be sent
   */
  public void send(final String payload) throws IOException {
    sendFrame(new WebSocketFrame(OpCode.TEXT, true, payload));
  }

  /**
   * send a Close frame for a protocol/UTF-8 error before tearing the
   * connection down: RFC 6455 5.5.1 requires the Close frame to be the
   * last frame on the wire, so an unmasked/invalid frame must not be
   * answered with a bare TCP EOF (which the peer can only report as 1006).
   */
  private void closeAfterProtocolError(final CloseCode code, final String reason) {
    try {
      close(code, reason, false);
    } catch (IOException sendFailure) {
      doClose(code, reason, false);
      return;
    }
    // the read loop already failed: do not wait for a peer echo that may
    // never arrive. close() recorded the code/reason and queued the Close
    // frame; flush it by completing the close now.
    final CloseInfo info = pendingClose;
    if (info != null && info.recorded()) {
      doClose(info.code(), info.reason(), info.initiatedByRemote());
    } else {
      doClose(code, reason, false);
    }
  }

  /**
   * write one frame under the connection lock: the only thread-safe
   * send primitive - concurrent senders are serialized here. subclasses
   * overriding sendFrame must preserve the locking
   * @param frame frame to write
   * @throws java.io.IOException if the session is closed or writing fails
   */
  public void sendFrame(final WebSocketFrame frame) throws IOException {
    lock.lock();
    try {
      if (state == WebSocketState.CLOSED) {
        throw new IOException("websocket is closed");
      }
      // RFC 6455 5.5.1: once the closing handshake has begun no further data
      // frame may go out. control frames stay sendable - they ARE the
      // handshake (the close echo at the top of this lock region, pongs)
      if (state == WebSocketState.CLOSING && !frame.getOpCode().isControlFrame()) {
        throw new IOException("websocket is closing");
      }
      writeFrameLocked(frame);
    } finally {
      lock.unlock();
    }
  }

  /**
   * the raw under-lock write primitive, without the lifecycle gate: the
   * buffered drain uses it so frames accepted BEFORE close() still flush
   * while the session already reads CLOSING. callers must hold {@link #lock}.
   */
  void writeFrameLocked(final WebSocketFrame frame) throws IOException {
    onFrameSent(frame);
    frame.write(this.out);
  }

}
