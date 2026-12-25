/*
 * Copyright (c) 2006, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package com.beeico.bixi.api;

import java.io.IOException;

/**
 * Project-owned middleware that authenticates every request through an
 * {@link AbstractAuthenticator} before the handler runs: on success the authenticated
 * {@link HttpPrincipal} is exposed via {@code HttpExchange.getPrincipal()};
 * on failure the middleware answers with the authenticator's 401/403 result
 * and the handler is never invoked. It is installed internally by
 * {@code AbstractHttpContext.setAuthenticator(...)} and can also be registered
 * explicitly through {@code ServerBuilder.middleware(...)}.
 */
public class AuthFilter extends AbstractFilter {

  // volatile: setAuthenticator runs on admin threads while request threads
  // read the field - without the happens-before edge an in-flight
  // connection could serve unauthenticated on a stale null forever, and a
  // concurrent null-set could NPE between the check and the call
  /** authenticator. */
  private volatile AbstractAuthenticator authenticator;

  /**
   * create the filter around the given authenticator; it may be
   * replaced later via {@link #setAuthenticator}
   * @param authenticator the authenticator to consult, may be {@code null}
   */
  public AuthFilter(final AbstractAuthenticator authenticator) {
    super();
    this.authenticator = authenticator;
  }

  /** the filter description shown in diagnostics */
  @Override
  public String description() {
    return "Authentication filter";
  }

  /**
   * replace the authenticator (takes effect for subsequent requests)
   * @param a the replacement authenticator, may be {@code null}
   */
  public void setAuthenticator(final AbstractAuthenticator a) { authenticator = a; }

  /**
   * The filter's implementation, which is invoked by the server
   */
  @Override
  public void doFilter(final HttpExchange t, final AbstractFilter.Chain chain) throws IOException {
    if (authenticator != null) {
      final AuthResult r = authenticator.authenticate(t);
      if (r instanceof AuthResult.Authenticated(HttpPrincipal principal)) {
        t.setPrincipal(principal);
        chain.doFilter(t);
      } else if (r instanceof AuthResult.Retry(int status1)) {
        // the reply goes out IMMEDIATELY: consuming the request body
        // first (the JDK-inherited behavior) read the RAW socket
        // stream forever on upgrade/CONNECT requests (getRequestBody
        // hands those out unframed - an unauthenticated client pinned
        // the connection thread and the 401 never went out), and let
        // a drip-fed body pin the thread even on normal requests.
        // the framework's own bounded drain (64KB/1s) after the
        // response handles the leftover bytes, exactly as it does
        // for any handler that ignores the body
        t.sendResponseHeaders(status1, -1);
      } else if (r instanceof AuthResult.Rejected(int status)) {
        t.sendResponseHeaders(status, -1);
      } else if (r == null) {
        // a null result must not fall through with no chain and no
        // response: the exchange would produce zero bytes, and the
        // connection would then be reused because the request side is
        // already at EOF
        t.sendResponseHeaders(401, -1);
      }
    } else {
      chain.doFilter(t);
    }
  }

}
