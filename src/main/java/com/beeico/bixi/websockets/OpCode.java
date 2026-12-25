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
 * AbstractWebSocket frame opcodes (RFC 6455 5.2): Continuation, Text, Binary and
 * the control frames Close, Ping, Pong.
 */
public enum OpCode {

  /**
   * Continuation of a fragmented message (0x0).
   */
  CONTINUATION(0),
  /**
   * UTF-8 text frame (0x1).
   */
  TEXT(1),
  /**
   * Binary frame (0x2).
   */
  BINARY(2),
  /**
   * Connection close control frame (0x8).
   */
  CLOSE(8),
  /**
   * Ping control frame (0x9).
   */
  PING(9),
  /**
   * Pong control frame (0xA).
   */
  PONG(10);

  // cached: values() clones the array, and find() runs per received frame
  /** values. */
  private static final OpCode[] _values = OpCode.values();

  /** code. */
  private final byte code;

  /**
   * the opcode for a wire value, or null for reserved/unknown values
   * @param value the wire opcode value
   * @return the matching opcode, or {@code null} for reserved values
   */
  public static OpCode find(final byte value) {
    for (final OpCode opcode : _values) {
      if (opcode.getValue() == value) {
        return opcode;
      }
    }
    return null;
  }

  OpCode(final int code) {
    this.code = (byte) code;
  }

  /**
   * the 4-bit wire value of this opcode
   * @return the 4-bit wire value
   */
  public byte getValue() { return this.code; }

  /**
   * true for Close/Ping/Pong: control frames must not be fragmented and
   * their payload is capped at 125 bytes (RFC 6455 5.5)
   * @return {@code true} for CLOSE, PING and PONG
   */
  public boolean isControlFrame() { return this == CLOSE || this == PING || this == PONG; }

}
