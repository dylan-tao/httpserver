/*
 * Copyright (c) 2005, Oracle and/or its affiliates. All rights reserved.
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

package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;

import java.io.IOException;
import java.net.InetSocketAddress;

/** HTTPS facade: all server behavior is inherited from the shared implementation. */
class HttpsServerImpl extends ServerFacadeImpl {

  HttpsServerImpl(final InetSocketAddress addr, final int backlog) throws IOException {
    this(addr, backlog, ServerOptions.defaults());
  }

  HttpsServerImpl(final InetSocketAddress addr, final int backlog, final ServerOptions options) throws IOException {
    this(addr, backlog, options, ServerConfig.defaults());
  }

  HttpsServerImpl(final InetSocketAddress addr, final int backlog, final ServerOptions options, final ServerConfig config)
      throws IOException {
    this(addr, backlog, options, config, null);
  }

  HttpsServerImpl(final InetSocketAddress addr, final int backlog, final ServerOptions options, final ServerConfig config,
      final ServerListener listener) throws IOException {
    super(addr, backlog, options, config, listener, "https");
  }

}
