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

package com.beeico.httpserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.Executor;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpHandler;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.HttpsConfigurator;
import com.beeico.httpserver.api.HttpsServer;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.api.ServerListener;
import com.beeico.httpserver.api.ServerOptions;

/** Shared implementation for both server facades; {@link HttpsServerImpl} only picks the protocol. */
class HttpServerImpl extends HttpsServer {

  final ServerImpl server;

  HttpServerImpl(InetSocketAddress addr, int backlog) throws IOException {
    this(addr, backlog, ServerOptions.defaults());
  }

  HttpServerImpl(InetSocketAddress addr, int backlog, ServerOptions options) throws IOException {
    this(addr, backlog, options, ServerConfig.defaults(), "http");
  }

  HttpServerImpl(InetSocketAddress addr, int backlog, ServerOptions options, ServerConfig config) throws IOException {
    this(addr, backlog, options, config, null, "http");
  }

  HttpServerImpl(InetSocketAddress addr, int backlog, ServerOptions options, ServerConfig config, ServerListener listener)
      throws IOException {
    this(addr, backlog, options, config, listener, "http");
  }

  protected HttpServerImpl(InetSocketAddress addr, int backlog, ServerOptions options, ServerConfig config, String protocol)
      throws IOException {
    this(addr, backlog, options, config, null, protocol);
  }

  protected HttpServerImpl(InetSocketAddress addr, int backlog, ServerOptions options, ServerConfig config,
      ServerListener listener, String protocol) throws IOException {
    server = new ServerImpl(this, protocol, addr, backlog, options, config, listener);
  }

  @Override
  public void setHttpsConfigurator(HttpsConfigurator config) {
    server.setHttpsConfigurator(config);
  }

  @Override
  public HttpsConfigurator getHttpsConfigurator() { return server.getHttpsConfigurator(); }

  @Override
  public void bind(InetSocketAddress addr, int backlog) throws IOException {
    server.bind(addr, backlog);
  }

  @Override
  public void start() {
    server.start();
  }

  @Override
  public void setExecutor(Executor executor) {
    server.setExecutor(executor);
  }

  @Override
  public Executor getExecutor() { return server.getExecutor(); }

  @Override
  public void stop(int delay) {
    server.stop(delay);
  }

  @Override
  public void stop() {
    server.stop();
  }

  @Override
  public void stop(Duration delay) {
    server.stop(delay);
  }

  @Override
  public boolean isRunning() { return server.isRunning(); }

  @Override
  public void awaitTermination() throws InterruptedException {
    server.awaitTermination();
  }

  @Override
  public HttpContextImpl createContext(String path, HttpHandler handler) {
    return server.createContext(path, handler);
  }

  @Override
  public HttpContextImpl createContext(String path) {
    return server.createContext(path);
  }

  @Override
  public HttpContextImpl createPreRendered(String path, com.beeico.httpserver.api.PreRendered response) {
    java.util.Objects.requireNonNull(path, "null path parameter");
    java.util.Objects.requireNonNull(response, "null response parameter");
    return server.createPreRendered(path, response, preRenderedHandler(response));
  }

  @Override
  public void removeContext(String path) throws IllegalArgumentException {
    server.removeContext(path);
  }

  @Override
  public void removeContext(HttpContext context) throws IllegalArgumentException {
    server.removeContext(context);
  }

  @Override
  public InetSocketAddress getAddress() { return server.getAddress(); }

}
