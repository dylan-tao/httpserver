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

/**
 * AbstractWebSocket close codes (RFC 6455 7.4.1 and the IANA registry).
 * <p>Wire contract: codes that must never be sent (1005, 1006, 1015 and the
 * unassigned 1016-2999 range) are still recognised by {@link #find(int)} for
 * reporting, but are sanitized on the send path - a peer never receives them
 * echoed back. A peer close frame carrying a reserved/illegal code is answered
 * with {@link #PROTOCOL_ERROR} (1002), invalid UTF-8 payload with
 * {@link #INVALID_FRAME_PAYLOAD_DATA} (1007), a malformed frame with 1002, and an
 * oversized message/frame with {@link #MESSAGE_TOO_BIG} (1009).
 * <p>{@link #TRY_AGAIN_LATER} (1013) is the local queue-resource rejection code
 * reported by {@link AbstractBufferedWebSocket#sendFrame(WebSocketFrame)}; it is not
 * sent as a close and does not end the session.
 * <p>Constants may be added in minor releases: exhaustive switches over this
 * enum should keep a default branch.
 */
public enum CloseCode {

  /**
   * Normal closure (1000).
   */
  NORMAL_CLOSURE(1000),
  /**
   * Endpoint going away (1001).
   */
  GOING_AWAY(1001),
  /**
   * Protocol error (1002).
   */
  PROTOCOL_ERROR(1002),
  /**
   * Unsupported data type (1003).
   */
  UNSUPPORTED_DATA(1003),
  /**
   * No status received (1005); must not be sent on the wire.
   */
  NO_STATUS_RCVD(1005),
  /**
   * Abnormal closure (1006); must not be sent on the wire.
   */
  ABNORMAL_CLOSURE(1006),
  /**
   * Invalid frame payload data, for example non-UTF-8 text (1007).
   */
  INVALID_FRAME_PAYLOAD_DATA(1007),
  /**
   * Policy violation (1008).
   */
  POLICY_VIOLATION(1008),
  /**
   * Message too big (1009).
   */
  MESSAGE_TOO_BIG(1009),
  /**
   * Mandatory extension missing (1010).
   */
  MANDATORY_EXT(1010),
  /**
   * Internal server error (1011).
   */
  INTERNAL_SERVER_ERROR(1011),
  /**
   * Try again later (1013); local queue-resource rejection, never sent as a close.
   */
  TRY_AGAIN_LATER(1013),
  /**
   * TLS handshake failure (1015); must not be sent on the wire.
   */
  TLS_HANDSHAKE(1015);

  // cached: values() clones the array on every call
  /** values. */
  private static final CloseCode[] _values = CloseCode.values();

  /** code. */
  private final int code;

  /**
   * the close code for a wire value, or null for unknown values
   * @param value the wire close code
   * @return the matching constant, or {@code null} when unknown
   */
  public static CloseCode find(final int value) {
    for (final CloseCode code : _values) {
      if (code.getValue() == value) {
        return code;
      }
    }
    return null;
  }

  CloseCode(final int code) {
    this.code = code;
  }

  /**
   * the 2-byte wire value of this close code
   * @return the 2-byte wire value
   */
  public int getValue() { return this.code; }

}
