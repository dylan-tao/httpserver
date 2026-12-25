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

import com.beeico.bixi.api.ServerConfig;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * A single AbstractWebSocket frame (RFC 6455 5): opcode, FIN bit, optional masking
 * key and payload. Frames are read from and written to the raw stream;
 * fragmented messages are reassembled via the
 * {@link #WebSocketFrame(OpCode, List)} constructor.
 */
public class WebSocketFrame {

  /**
   * Charset used for AbstractWebSocket text frames (UTF-8).
   */
  public static final Charset TEXT_CHARSET = StandardCharsets.UTF_8;

  /**
   * one strict decoder per thread: CharsetDecoder is stateful and not
   * thread-safe, and allocating one per text frame was pure overhead.
   * reset() restores the decode state while keeping the REPORT actions
   */
  private static final ThreadLocal<java.nio.charset.CharsetDecoder> TEXT_DECODER =
      ThreadLocal.withInitial(() -> TEXT_CHARSET.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT));

  /** opCode. */
  private OpCode opCode;

  /** fin. */
  private boolean fin;

  /** maskingKey. */
  private byte[] maskingKey;

  /**
   * the mask bit as it arrived on the wire. kept separately from
   * {@code maskingKey} (the WRITE-side mask state): a received frame's
   * payload is plaintext and {@code maskingKey} is nulled so an echoing
   * handler cannot re-mask it, but the read loop still needs the wire
   * fact to enforce client masking (RFC 6455 5.1)
   */
  private boolean clientMasked;

  /** payload. */
  private byte[] payload;

  // --------------------------------GETTERS---------------------------------

  /** _payloadLength. */
  private int _payloadLength;

  /** _payloadString. */
  private String _payloadString;

  /**
   * decode a text payload strictly: malformed UTF-8 throws (and maps to
   * close code 1007) instead of being silently replaced with U+FFFD
   * @param payload UTF-8 encoded text bytes
   * @return the decoded text
   * @throws java.nio.charset.CharacterCodingException if the bytes are not valid UTF-8
   */
  public static String binary2Text(final byte[] payload) throws CharacterCodingException {
    return binary2Text(payload, 0, payload.length);
  }

  /**
   * Decodes a region of text payload bytes as strict UTF-8.
   * @param payload byte array containing the text
   * @param offset start offset in the array
   * @param length number of bytes to decode
   * @return the decoded text
   * @throws java.nio.charset.CharacterCodingException if the bytes are not valid UTF-8
   */
  public static String binary2Text(final byte[] payload, final int offset, final int length) throws CharacterCodingException {
    // String(byte[], UTF_8) silently replaces malformed sequences with
    // U+FFFD and never throws - a strict decoder rejects invalid UTF-8
    // text payloads with 1007 (RFC 6455 8.1)
    final java.nio.charset.CharsetDecoder decoder = TEXT_DECODER.get();
    try {
      decoder.reset();
      return decoder.decode(java.nio.ByteBuffer.wrap(payload, offset, length)).toString();
    } finally {
      TEXT_DECODER.remove();
    }
  }

  private static int checkedRead(final int read) throws IOException {
    if (read < 0) {
      throw new EOFException();
    }
    return read;
  }

  /**
   * read and validate one frame from the stream: reserved bits, unknown
   * opcodes, fragmented control frames, non-minimal length encodings,
   * control payload caps and the configured max frame size are all
   * rejected here. a Close frame is returned as a {@link CloseFrame}
   * <p>
   * the frame cap here is the JVM-wide default, not the cap of whichever
   * server the stream belongs to: a parser mounted on two servers with
   * different {@code http2.maxFrameSize} / {@code webSocket.maxMessageSize}
   * settings would accept what the stricter one refuses. use the
   * {@link #read(InputStream, ServerConfig)} overload with
   * {@code exchange.config()} whenever a server is at hand.
   * @param in stream positioned at the next frame
   * @return the parsed frame
   * @throws java.io.IOException if reading fails or the frame is invalid
   */
  public static WebSocketFrame read(final InputStream in) throws IOException {
    return read(in, ServerConfig.defaults());
  }

  /**
   * read a frame using the effective per-server configuration
   * @param in stream positioned at the next frame
   * @param config server configuration supplying the frame size limit
   * @return the parsed frame
   * @throws java.io.IOException if reading fails or the frame is invalid
   */
  public static WebSocketFrame read(final InputStream in, final ServerConfig config) throws IOException {
    final byte head = (byte) checkedRead(in.read());
    final boolean fin = (head & 0x80) != 0;
    final OpCode opCode = OpCode.find((byte) (head & 0x0F));
    if ((head & 0x70) != 0) {
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR,
          "The reserved bits (" + Integer.toBinaryString(head & 0x70) + ") must be 0.");
    }
    if (opCode == null) {
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR,
          "Received frame with reserved/unknown opcode " + (head & 0x0F) + ".");
    } else if (opCode.isControlFrame() && !fin) {
      throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Fragmented control frame.");
    }

    final WebSocketFrame frame = new WebSocketFrame(opCode, fin);
    frame.readPayloadInfo(in);
    // bound the frame size before the payload buffer is allocated
    if (frame._payloadLength > config.getWebSocketMaxFrameSize()) {
      throw new WebSocketException(CloseCode.MESSAGE_TOO_BIG, "Frame payload of " + frame._payloadLength
          + " bytes exceeds the configured maximum of " + config.getWebSocketMaxFrameSize() + " bytes.");
    }
    frame.readPayload(in);
    if (frame.getOpCode() == OpCode.CLOSE) {
      return new CloseFrame(frame);
    } else {
      return frame;
    }
  }

  /**
   * encode a text payload as UTF-8 bytes
   * @param payload text to encode
   * @return the UTF-8 bytes
   */
  public static byte[] text2Binary(final String payload) {
    return payload.getBytes(WebSocketFrame.TEXT_CHARSET);
  }

  private WebSocketFrame(final OpCode opCode, final boolean fin) {
    setOpCode(opCode);
    setFin(fin);
  }

  /**
   * a frame with a binary payload; control frame payloads above the
   * 125-byte protocol cap are rejected up front
   * @param opCode frame opcode
   * @param fin whether this frame terminates the message
   * @param payload payload bytes; copied defensively
   */
  public WebSocketFrame(final OpCode opCode, final boolean fin, final byte[] payload) {
    this(opCode, fin);
    if ((opCode == OpCode.CLOSE || opCode == OpCode.PING || opCode == OpCode.PONG) && payload != null && payload.length > 125) {
      // control frame payloads are capped at 125 bytes (RFC 6455 5.5):
      // emitting a larger one makes every compliant peer fail the
      // connection
      throw new IllegalArgumentException("control frame payload exceeds 125 bytes: " + payload.length);
    }
    // defensive copy: send(byte[]) enqueues the frame and AbstractBufferedWebSocket
    // writes it asynchronously, so a caller reusing its buffer after send()
    // would otherwise mutate bytes already on their way to the wire
    setBinaryPayload(payload == null ? new byte[0] : payload.clone());
  }

  /**
   * a frame with a UTF-8 text payload
   * @param opCode frame opcode
   * @param fin whether this frame terminates the message
   * @param payload UTF-8 text payload
   * @throws java.nio.charset.CharacterCodingException if the text cannot be encoded
   */
  public WebSocketFrame(final OpCode opCode, final boolean fin, final String payload) throws CharacterCodingException {
    this(opCode, fin);
    setTextPayload(payload);
  }

  /**
   * reassemble a fragmented message from its continuation frames; the
   * aggregate size is bounded by the int payload length
   * @param opCode opcode of the reassembled message
   * @param fragments fragments in order
   * @throws WebSocketException if the aggregate payload exceeds the maximum frame length
   */
  public WebSocketFrame(final OpCode opCode, final List<WebSocketFrame> fragments) throws WebSocketException {
    setOpCode(opCode);
    setFin(true);

    long totalLength = 0;
    for (final WebSocketFrame inter : fragments) {
      totalLength += inter.getBinaryPayload().length;
    }
    if (totalLength > Integer.MAX_VALUE) {
      throw new WebSocketException(CloseCode.MESSAGE_TOO_BIG, "Max frame length has been exceeded.");
    }
    this._payloadLength = (int) totalLength;
    final byte[] merged = new byte[this._payloadLength];
    int offset = 0;
    for (final WebSocketFrame inter : fragments) {
      System.arraycopy(inter.getBinaryPayload(), 0, merged, offset, inter.getBinaryPayload().length);
      offset += inter.getBinaryPayload().length;
    }
    setBinaryPayload(merged);
  }

  /**
   * Creates a copy of another frame.
   * @param clone frame to copy
   */
  public WebSocketFrame(final WebSocketFrame clone) {
    setOpCode(clone.getOpCode());
    setFin(clone.isFin());
    setBinaryPayload(clone.getBinaryPayload());
    setMaskingKey(clone.getMaskingKey());
    // the wire fact survives the wrapping (e.g. read() returns received
    // close frames as CloseFrame): the read loop's client-mask check
    // runs on the wrapped object
    this.clientMasked = clone.wasClientMasked();
  }

  /**
   * the (unmasked) payload bytes; null for a frame without payload
   * @return the unmasked payload bytes, or {@code null} when the frame carries none
   */
  public final byte[] getBinaryPayload() { return this.payload; }

  /**
   * the 4-byte masking key, or null for an unmasked frame
   * @return the 4-byte masking key, or {@code null} for an unmasked frame
   */
  public byte[] getMaskingKey() { return this.maskingKey; }

  /**
   * this frame's opcode
   * @return the frame opcode
   */
  public OpCode getOpCode() { return this.opCode; }

  // --------------------------------SERIALIZATION---------------------------

  /**
   * the payload decoded as strict UTF-8; only meaningful for text
   * frames (other opcodes decode their bytes verbatim)
   * @return the payload decoded as strict UTF-8
   */
  public String getTextPayload() {
    if (this._payloadString == null) {
      try {
        this._payloadString = binary2Text(getBinaryPayload());
      } catch (CharacterCodingException e) {
        throw new IllegalStateException("Undetected CharacterCodingException", e);
      }
    }
    return this._payloadString;
  }

  /**
   * true when this frame terminates a message (not a continuation)
   * @return {@code true} when this frame terminates a message
   */
  public boolean isFin() { return this.fin; }

  /**
   * true when the frame carries a 4-byte masking key
   * @return {@code true} when a 4-byte masking key is present
   */
  public boolean isMasked() { return this.maskingKey != null && this.maskingKey.length == 4; }

  /**
   * whether the frame arrived masked on the wire (read-side fact)
   * @return {@code true} when the frame arrived masked on the wire
   */
  public boolean wasClientMasked() {
    return this.clientMasked;
  }

  private String payloadToString() {
    if (this.payload == null) {
      return "null";
    } else {
      final StringBuilder sb = new StringBuilder();
      sb.append('[').append(this.payload.length).append("b] ");
      if (getOpCode() == OpCode.TEXT) {
        final String text = getTextPayload();
        if (text.length() > 100) {
          sb.append(text, 0, 100).append("...");
        } else {
          sb.append(text);
        }
      } else {
        sb.append("0x");
        for (int i = 0; i < Math.min(this.payload.length, 50); ++i) {
          sb.append(String.format("%02X", this.payload[i] & 0xFF));
        }
        if (this.payload.length > 50) {
          sb.append("...");
        }
      }
      return sb.toString();
    }
  }

  private void readPayload(final InputStream in) throws IOException {
    this.payload = new byte[this._payloadLength];
    int read = 0;
    while (read < this._payloadLength) {
      read += checkedRead(in.read(this.payload, read, this._payloadLength - read));
    }

    if (isMasked()) {
      unmask(this.payload, this.maskingKey);
      // the payload is now plaintext: keep the key and a handler echoing
      // this frame back would mask it AGAIN (the server never masks
      // outbound frames, RFC 6455 5.1). the wire fact lives on in
      // clientMasked for the read loop's protocol enforcement
      this.clientMasked = true;
      this.maskingKey = null;
    }

    // Test for Unicode errors - only for a COMPLETE unfragmented text
    // message: a fragment may legally end mid code point (RFC 6455 5.6,
    // 8.2), so fragmented messages are validated on aggregation instead
    if (getOpCode() == OpCode.TEXT && isFin()) {
      this._payloadString = binary2Text(getBinaryPayload());
    }
  }

  /**
   * SWAR unmasking: the 4-byte key is broadcast into a 64-bit register once,
   * then the payload is XORed 8 bytes per iteration. a byte-at-a-time
   * loop would dominate masked-frame parsing per frame on large
   * payloads (bulk uploads are always client-masked, RFC 6455 5.1); the
   * tail runs under it with the classic indexed loop
   */
  private static void unmask(final byte[] payload, final byte[] key) {
    final long k64;
    if (payload.length >= 8) {
      // 4 key bytes repeated twice into a long, matching the key's
      // period-4 alignment at every 8-byte stride
      k64 = (key[0] & 0xFFL) << 56 | (key[1] & 0xFFL) << 48 | (key[2] & 0xFFL) << 40 | (key[3] & 0xFFL) << 32
          | (key[0] & 0xFFL) << 24 | (key[1] & 0xFFL) << 16 | (key[2] & 0xFFL) << 8 | (key[3] & 0xFFL);
      int i = 0;
      final ByteBuffer bb = ByteBuffer.wrap(payload);
      for (; i + 8 <= payload.length; i += 8) {
        bb.putLong(i, bb.getLong(i) ^ k64);
      }
      for (; i < payload.length; i++) {
        payload[i] ^= key[i & 3];
      }
      return;
    }
    for (int i = 0; i < payload.length; i++) {
      payload[i] ^= key[i & 3];
    }
  }

  // --------------------------------ENCODING--------------------------------

  private void readPayloadInfo(final InputStream in) throws IOException {
    final byte b = (byte) checkedRead(in.read());
    final boolean masked = (b & 0x80) != 0;

    this._payloadLength = (byte) (0x7F & b);
    if (this._payloadLength == 126) {
      // checkedRead must return int for this to work
      this._payloadLength = (checkedRead(in.read()) << 8 | checkedRead(in.read())) & 0xFFFF;
      if (this._payloadLength < 126) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR,
            "Invalid data frame 2byte length. (not using minimal length encoding)");
      }
    } else if (this._payloadLength == 127) {
      final long payloadLen = (long) checkedRead(in.read()) << 56 | (long) checkedRead(in.read()) << 48
          | (long) checkedRead(in.read()) << 40 | (long) checkedRead(in.read()) << 32 | (long) checkedRead(in.read()) << 24
          | checkedRead(in.read()) << 16 | checkedRead(in.read()) << 8 | checkedRead(in.read());
      if (payloadLen < 65_536) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR,
            "Invalid data frame 4byte length. (not using minimal length encoding)");
      }
      if (payloadLen > Integer.MAX_VALUE) {
        throw new WebSocketException(CloseCode.MESSAGE_TOO_BIG, "Max frame length has been exceeded.");
      }
      this._payloadLength = (int) payloadLen;
    }

    if (this.opCode.isControlFrame()) {
      if (this._payloadLength > 125) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Control frame with payload length > 125 bytes.");
      }
      if (this.opCode == OpCode.CLOSE && this._payloadLength == 1) {
        throw new WebSocketException(CloseCode.PROTOCOL_ERROR, "Received close frame with payload len 1.");
      }
    }

    if (masked) {
      readMaskingKey(in);
    }
  }

  private void readMaskingKey(final InputStream in) throws IOException {
    this.maskingKey = new byte[4];
    int read = 0;
    while (read < this.maskingKey.length) {
      read += checkedRead(in.read(this.maskingKey, read, this.maskingKey.length - read));
    }
  }

  /**
   * replace the payload bytes (invalidates the cached text form)
   * @param payload new payload bytes, used as supplied
   */
  public final void setBinaryPayload(final byte[] payload) {
    this.payload = payload;
    this._payloadLength = payload.length;
    this._payloadString = null;
  }

  /**
   * set whether this frame terminates a message
   * @param fin whether this frame terminates the message
   */
  public final void setFin(final boolean fin) { this.fin = fin; }

  /**
   * set the masking key (exactly 4 bytes, or null to unmask)
   * @param maskingKey 4-byte masking key, or {@code null} to clear it
   */
  public final void setMaskingKey(final byte[] maskingKey) {
    if (maskingKey != null && maskingKey.length != 4) {
      throw new IllegalArgumentException("MaskingKey " + Arrays.toString(maskingKey) + " hasn't length 4");
    }
    this.maskingKey = maskingKey;
  }

  /**
   * change this frame's opcode
   * @param opcode the new opcode
   */
  public final void setOpCode(final OpCode opcode) { this.opCode = opcode; }

  /**
   * replace the payload with the UTF-8 encoding of the given text
   * @param payload text to encode as the payload
   * @throws java.nio.charset.CharacterCodingException if encoding fails
   */
  public final void setTextPayload(final String payload) throws CharacterCodingException {
    this.payload = text2Binary(payload);
    // the wire length is the UTF-8 byte count, not the String's UTF-16 length:
    // "é" is one char but two bytes, and a stale short length misreports the frame
    this._payloadLength = this.payload.length;
    this._payloadString = payload;
  }

  // --------------------------------CONSTANTS-------------------------------

  @Override
  public String toString() {
    return "WS[" + getOpCode() + ", " + (isFin() ? "fin" : "inter") + ", " + (isMasked() ? "masked" : "unmasked") + ", "
        + payloadToString() + ']';
  }

  // ------------------------------------------------------------------------

  /**
   * serialize this frame (header, length, optional mask, payload) and
   * flush the stream. the fixed part is emitted as ONE array write: the
   * old per-byte writes cost a call and a bounds check each, which
   * dominated small/control frames (ping/close/short text)
   * @param out destination stream
   * @throws java.io.IOException if writing fails
   */
  public void write(final OutputStream out) throws IOException {
    byte header = 0;
    if (this.fin) {
      header |= 0x80;
    }
    header |= this.opCode.getValue() & 0x0F;

    this._payloadLength = getBinaryPayload().length;
    // max fixed part: 1 opcode + 1 length + 8 extended + 4 mask = 14
    final byte[] fixed = new byte[14]; // stack-confined: scalar-replaced by JIT
    int n = 0;
    fixed[n++] = header;
    if (this._payloadLength <= 125) {
      fixed[n++] = isMasked() ? (byte) (0x80 | this._payloadLength) : (byte) this._payloadLength;
    } else if (this._payloadLength <= 0xFFFF) {
      fixed[n++] = isMasked() ? (byte) 0xFE : (byte) 126;
      fixed[n++] = (byte) (this._payloadLength >>> 8);
      fixed[n++] = (byte) this._payloadLength;
    } else {
      fixed[n++] = isMasked() ? (byte) 0xFF : (byte) 127;
      // _payloadLength is an int (max 31 bits), so the top 4 of the 8
      // length bytes are always zero
      fixed[n++] = 0;
      fixed[n++] = 0;
      fixed[n++] = 0;
      fixed[n++] = 0;
      fixed[n++] = (byte) (this._payloadLength >>> 24);
      fixed[n++] = (byte) (this._payloadLength >>> 16);
      fixed[n++] = (byte) (this._payloadLength >>> 8);
      fixed[n++] = (byte) this._payloadLength;
    }
    if (isMasked()) {
      System.arraycopy(this.maskingKey, 0, fixed, n, 4);
      n += 4;
    }
    out.write(fixed, 0, n);

    if (isMasked()) {
      // client-mode frames (the server never masks, RFC 6455 5.1):
      // mask into a scratch buffer rather than per-byte writes
      final byte[] framePayload = getBinaryPayload();
      final byte[] masked = new byte[framePayload.length];
      final byte[] key = this.maskingKey;
      for (int i = 0; i < framePayload.length; i++) {
        masked[i] = (byte) (framePayload[i] ^ key[i & 3]);
      }
      out.write(masked);
    } else {
      out.write(getBinaryPayload());
    }
    out.flush();
  }

}
