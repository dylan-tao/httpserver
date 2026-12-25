/*
 * Copyright (c) 2005, 2023, Oracle and/or its affiliates. All rights reserved.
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

import com.beeico.bixi.api.AuthFilter;
import com.beeico.bixi.api.AbstractAuthenticator;
import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.AbstractHttpServer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AbstractHttpContext represents a mapping between a protocol (http or https) together
 * with a root URI path
 * to a {@link HttpHandler} which is invoked to handle requests destined
 * for the protocol/path on the associated AbstractHttpServer.
 * <p>
 * AbstractHttpContext instances are created by
 * {@link AbstractHttpServer#createContext(String,HttpHandler)}
 * <p>
 */
class HttpContextImpl extends AbstractHttpContext {

  /** path. */
  private final String path;

  /** protocol. */
  private final String protocol;

  /** server. */
  private final ServerImpl server;

  /** authfilter. */
  private final AuthFilter authfilter;

  /** String. */
  private final Map<String, Object> attributes = new ConcurrentHashMap<>();

  /** system middleware, not visible to applications */
  private final List<AbstractFilter> sfilters;

  /** user middleware, set by applications */
  private final List<AbstractFilter> ufilters = new ArrayList<>();

  /** volatile cache of !ufilters.isEmpty() so the hot path avoids the monitor */
  private volatile boolean hasUserFilters;

  /** authenticator. */
  private volatile AbstractAuthenticator authenticator;

  /** handler. */
  private volatile HttpHandler handler;

  /** cached chain over the current snapshot */
  private volatile AbstractFilter.Chain pipelineChain;

  /** pipelineHandler. */
  private volatile HttpHandler pipelineHandler;

  /**
   * Configuration-time immutable middleware pipeline. The snapshot is
   * rebuilt only when the handler or the user middleware list changes;
   * concurrent exchanges share one chain instance.
   */
  AbstractFilter.Chain getFilterChain() {
    final HttpHandler h = handler;
    final AbstractFilter.Chain cached = pipelineChain;
    if (cached != null && pipelineHandler == h) {
      return cached;
    }
    return rebuildPipeline(h);
  }

  private synchronized AbstractFilter.Chain rebuildPipeline(final HttpHandler h) {
    final AbstractFilter.Chain cached = pipelineChain;
    if (cached != null && pipelineHandler == h) {
      return cached;
    }
    final AbstractFilter[] snapshot = new AbstractFilter[sfilters.size() + ufilters.size()];
    int index = 0;
    for (final AbstractFilter filter : sfilters) {
      snapshot[index++] = filter;
    }
    for (final AbstractFilter filter : ufilters) {
      snapshot[index++] = filter;
    }
    final AbstractFilter.Chain chain = new AbstractFilter.Chain(snapshot, h);
    pipelineChain = chain;
    pipelineHandler = h;
    return chain;
  }

  private void invalidatePipeline() {
    pipelineChain = null;
  }

  /** Appends user middleware and invalidates the cached pipeline. */
  @Override
  public synchronized void addFilter(final AbstractFilter filter) {
    Objects.requireNonNull(filter, "null filter");
    ufilters.add(filter);
    hasUserFilters = true;
    invalidatePipeline();
  }

  /** True when user middleware has been registered on this context. */
  boolean hasUserFilters() {
    return hasUserFilters;
  }

  /** True when an authenticator is configured on this context. */
  boolean hasAuthenticator() {
    return authenticator != null;
  }

  /**
   * constructor is package private.
   */
  HttpContextImpl(final String protocol, final String path, final HttpHandler cb, final ServerImpl server) {
    super();
    if (path == null || protocol == null || path.isEmpty() || path.charAt(0) != '/') {
      throw new IllegalArgumentException("Illegal value for path or protocol");
    }
    this.protocol = protocol.toLowerCase(Locale.ROOT);
    this.path = path;
    if (!this.protocol.equals("http") && !this.protocol.equals("https")) {
      throw new IllegalArgumentException("Illegal value for protocol");
    }
    this.handler = cb;
    this.server = server;
    authfilter = new AuthFilter(null);
    sfilters = List.of(authfilter);
  }

  /**
   * returns the handler for this context
   * @return the HttpHandler for this context
   */
  @Override
  public HttpHandler getHandler() { return handler; }

  @Override
  public void setHandler(final HttpHandler h) {
    Objects.requireNonNull(h, "Null handler parameter");
    if (handler != null) {
      throw new IllegalArgumentException("handler already set");
    }
    handler = h;
    invalidatePipeline();
  }

  /**
   * returns the path this context was created with
   * @return this context's path
   */
  @Override
  public String getPath() { return path; }

  /**
   * returns the server this context was created with
   * @return this context's server
   */
  @Override
  public AbstractHttpServer getServer() { return server.getWrapper(); }

  ServerImpl getServerImpl() { return server; }

  /**
   * returns the protocol this context was created with
   * @return this context's path
   */
  public String getProtocol() { return protocol; }

  /**
   * returns a mutable Map, which can be used to pass
   * configuration and other data to AbstractFilter modules
   * and to the context's exchange handler.
   * <p>
   * Every attribute stored in this Map will be visible to
   * every HttpExchange processed by this context
   */
  @Override
  public Map<String, Object> getAttributes() { return attributes; }

  @Override
  public void setAuthenticator(final AbstractAuthenticator auth) {
    authenticator = auth;
    authfilter.setAuthenticator(auth);
  }

  @Override
  public AbstractAuthenticator getAuthenticator() { return authenticator; }

}
