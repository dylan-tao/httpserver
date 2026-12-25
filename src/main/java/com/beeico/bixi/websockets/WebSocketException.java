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

import java.io.IOException;

/**
 * A AbstractWebSocket protocol violation carrying the close code and reason that
 * the connection should be closed with (RFC 6455 7.4).
 */
public class WebSocketException extends IOException {

  private static final long serialVersionUID = 1L;

  /**
   * The close code the connection should be closed with.
   */
  private final CloseCode code;

  /**
   * The human-readable close reason.
   */
  private final String reason;

  /**
   * Creates an exception with the given close code and reason.
   * @param code the close code to send
   * @param reason the human-readable reason
   */
  public WebSocketException(final CloseCode code, final String reason) {
    this(code, reason, null);
  }

  /**
   * Creates an exception with the given close code, reason and cause.
   * @param code the close code to send
   * @param reason the human-readable reason
   * @param cause the underlying failure, may be {@code null}
   */
  public WebSocketException(final CloseCode code, final String reason, final Exception cause) {
    super(code + ": " + reason, cause);
    this.code = code;
    this.reason = reason;
  }

  /**
   * Creates an internal-error exception wrapping the given cause.
   * @param cause the underlying failure
   */
  public WebSocketException(final Exception cause) {
    this(CloseCode.INTERNAL_SERVER_ERROR, cause.toString(), cause);
  }

  /**
   * the close code the connection should be closed with
   * @return the close code
   */
  public CloseCode getCode() { return this.code; }

  /**
   * the human-readable close reason
   * @return the close reason
   */
  public String getReason() { return this.reason; }

}
