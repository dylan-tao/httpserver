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
 * WebSocket close codes (RFC 6455 7.4.1 and the IANA registry).
 * <p>Wire contract: codes that must never be sent (1005, 1006, 1015 and the
 * unassigned 1016-2999 range) are still recognised by {@link #find(int)} for
 * reporting, but are sanitized on the send path - a peer never receives them
 * echoed back. A peer close frame carrying a reserved/illegal code is answered
 * with {@link #ProtocolError} (1002), invalid UTF-8 payload with
 * {@link #InvalidFramePayloadData} (1007), a malformed frame with 1002, and an
 * oversized message/frame with {@link #MessageTooBig} (1009).
 * <p>{@link #TryAgainLater} (1013) is the local queue-resource rejection code
 * reported by {@link BufferedWebSocket#sendFrame(WebSocketFrame)}; it is not
 * sent as a close and does not end the session.
 * <p>Constants may be added in minor releases: exhaustive switches over this
 * enum should keep a default branch.
 */
public enum CloseCode {

  NormalClosure(1000),
  GoingAway(1001),
  ProtocolError(1002),
  UnsupportedData(1003),
  NoStatusRcvd(1005),
  AbnormalClosure(1006),
  InvalidFramePayloadData(1007),
  PolicyViolation(1008),
  MessageTooBig(1009),
  MandatoryExt(1010),
  InternalServerError(1011),
  TryAgainLater(1013),
  TLSHandshake(1015);

  // cached: values() clones the array on every call
  private static final CloseCode[] _values = CloseCode.values();

  /** the close code for a wire value, or null for unknown values */
  public static CloseCode find(int value) {
    for (CloseCode code : _values) {
      if (code.getValue() == value) {
        return code;
      }
    }
    return null;
  }

  private final int code;

  CloseCode(int code) {
    this.code = code;
  }

  /** the 2-byte wire value of this close code */
  public int getValue() { return this.code; }

}
