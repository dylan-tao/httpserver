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

import java.nio.charset.CharacterCodingException;
import java.util.Arrays;

/**
 * A Close control frame (RFC 6455 5.5.1): the payload carries a 2-byte
 * close code and an optional UTF-8 reason, truncated to the 125-byte
 * control frame cap without splitting a UTF-8 sequence.
 */
public class CloseFrame extends WebSocketFrame {

  /** _closeCode. */
  private CloseCode _closeCode;

  /** _closeReason. */
  private String _closeReason;

  /**
   * the raw 2-byte wire code, or -1 when the payload carried none: the enum
   * mapping is null for every unmapped value, which cannot distinguish an
   * ILLEGAL code (1005/1006/1015, the unassigned 1016-2999) from a legal
   * private-use one (3000-4999) - the receiver-side validation needs the
   * raw value
   */
  private int rawCode = -1;

  private static byte[] generatePayload(final CloseCode code, final String closeReason) {
    if (code != null) {
      // a null reason is a legal close(code, null) call: handing it to
      // text2Binary would NPE, so it becomes the empty string
      byte[] reasonBytes = text2Binary(closeReason == null ? "" : closeReason);
      // a control frame payload is limited to 125 bytes (2 code + 123 reason)
      reasonBytes = truncateToValidUtf8(reasonBytes, 123);
      final byte[] payload = new byte[reasonBytes.length + 2];
      payload[0] = (byte) (code.getValue() >> 8 & 0xFF);
      payload[1] = (byte) (code.getValue() & 0xFF);
      System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
      return payload;
    } else {
      return new byte[0];
    }
  }

  /** truncate to at most limit bytes without cutting inside a multi byte UTF-8 sequence */
  private static byte[] truncateToValidUtf8(final byte[] bytes, final int limit) {
    if (bytes.length <= limit) {
      return bytes;
    }
    byte[] truncated = Arrays.copyOf(bytes, limit);
    // strip trailing continuation bytes (10xxxxxx) of a cut sequence
    while (truncated.length > 0 && (truncated[truncated.length - 1] & 0xC0) == 0x80) {
      truncated = Arrays.copyOf(truncated, truncated.length - 1);
    }
    // a leading byte (11xxxxxx) left without its continuation bytes is also invalid
    if (truncated.length > 0 && (truncated[truncated.length - 1] & 0x80) != 0) {
      truncated = Arrays.copyOf(truncated, truncated.length - 1);
    }
    return truncated;
  }

  /**
   * build a Close frame to send: code and reason are encoded into the
   * payload, the reason truncated to 123 bytes at a UTF-8 boundary
   * @param code the close code to send
   * @param closeReason the close reason, may be {@code null}
   * @throws java.nio.charset.CharacterCodingException if the reason cannot be encoded as UTF-8
   */
  public CloseFrame(final CloseCode code, final String closeReason) throws CharacterCodingException {
    super(OpCode.CLOSE, true, generatePayload(code, closeReason));
  }

  /**
   * parse a received Close frame: extracts the close code and reason
   * @param wrap the received frame to parse
   * @throws java.nio.charset.CharacterCodingException if the reason is not valid UTF-8
   */
  public CloseFrame(final WebSocketFrame wrap) throws CharacterCodingException {
    super(wrap);
    if (wrap.getOpCode() != OpCode.CLOSE) {
      throw new IllegalArgumentException("CloseFrame requires a Close opcode");
    }
    if (wrap.getBinaryPayload().length >= 2) {
      final int codeValue = (wrap.getBinaryPayload()[0] & 0xFF) << 8 | wrap.getBinaryPayload()[1] & 0xFF;
      this.rawCode = codeValue;
      this._closeCode = CloseCode.find(codeValue);
      this._closeReason = binary2Text(getBinaryPayload(), 2, getBinaryPayload().length - 2);
    }
  }

  /**
   * the received close code, or null when the payload carried none
   * @return the close code, or {@code null} when the payload carried none
   */
  public CloseCode getCloseCode() { return this._closeCode; }

  /**
   * the raw wire close code (unmapped values included), or -1 when none
   * @return the raw wire close code, or {@code -1} when none was present
   */
  public int getRawCode() { return this.rawCode; }

  /**
   * the received close reason, or null
   * @return the close reason, or {@code null}
   */
  public String getCloseReason() { return this._closeReason; }

}
