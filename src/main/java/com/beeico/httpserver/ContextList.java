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

package com.beeico.httpserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import com.beeico.httpserver.api.HttpHandler;

class ContextList {

  private final List<HttpContextImpl> list = new CopyOnWriteArrayList<>();

  /**
   * exact-match lookup cache keyed by the path alone: every context of
   * this list is created with the SAME server protocol token, so a
   * (protocol, path) pair key carried a dead dimension - and allocated
   * a CacheKey record per request. the cached context is always an
   * exact path match (see findContext), so the path alone identifies it
   */
  private final Map<String, HttpContextImpl> cache = new ConcurrentHashMap<>();

  /**
   * serializes add/remove against each other (rare admin operations).
   * a plain monitor suffices: JEP 491 (JDK 24) removed virtual-thread
   * pinning on synchronized, and no ReentrantLock feature is used.
   */
  private final Object lock = new Object();

  public void add(HttpContextImpl ctx) {
    synchronized (lock) {
      assert ctx.getPath() != null;
      if (contains(ctx)) {
        throw new IllegalArgumentException("cannot add context to list");
      }
      list.add(ctx);
      // no cache invalidation needed: the cache only stores exact
      // matches (see findContext), and a context registered at a
      // different path can never outrank an exact match for its own
      // path. if the caching policy is ever relaxed to prefix
      // matches, add() must invalidate entries under the new path
      // (guarded by ContextListCacheTest)
    }
  }

  boolean contains(HttpContextImpl ctx) {
    return findContext(ctx.getProtocol(), ctx.getPath(), true) != null;
  }

  /**
   * snapshot of the registered handlers, for the idle reclaim pass. CopyOnWrite
   * iteration, so a concurrent createContext needs no lock here
   */
  List<HttpHandler> handlers() {
    List<HttpHandler> out = new ArrayList<>(list.size());
    for (HttpContextImpl ctx : list) {
      out.add(ctx.getHandler());
    }
    return out;
  }

  /*
   * initially contexts are located only by protocol:path.
   * Context with longest prefix matches (currently case-sensitive)
   */
  HttpContextImpl findContext(String protocol, String path) {
    var ctx = cache.get(path);
    if (ctx != null)
      return ctx;
    ctx = findContext(protocol, path, false);
    // only cache exact matches, otherwise path parameters will
    // explode memory
    if (ctx != null && ctx.getPath().equals(path)) {
      // put under the remove lock: a removeContext landing between the
      // miss-scan and this put would otherwise permanently cache the
      // removed handler (the identity-based invalidation can never
      // match a later re-registered context, so the stale entry is
      // unfixable). under the lock, a concurrent remove either waits
      // and invalidates our entry, or has already removed the context
      // and the contains() check suppresses the put
      synchronized (lock) {
        if (list.contains(ctx)) {
          cache.put(path, ctx);
        }
      }
    }
    return ctx;
  }

  HttpContextImpl findContext(String protocol, String path, boolean exact) {
    String longest = "";
    HttpContextImpl lc = null;
    for (HttpContextImpl ctx : list) {
      // case-insensitive without toLowerCase(): the protocol token is a
      // small fixed set, equalsIgnoreCase avoids one String per lookup
      if (!ctx.getProtocol().equalsIgnoreCase(protocol)) {
        continue;
      }
      String cpath = ctx.getPath();
      if (exact && !cpath.equals(path)) {
        continue;
      } else if (!exact && !pathStartsWithSegment(path, cpath)) {
        continue;
      }
      if (cpath.length() > longest.length()) {
        longest = cpath;
        lc = ctx;
      }
    }
    return lc;
  }

  /**
   * Prefix match on path-segment boundaries: a context of "/foo" must not
   * capture "/foobar". The root context "/" matches every path.
   */
  private static boolean pathStartsWithSegment(String path, String contextPath) {
    if (contextPath.equals("/")) {
      return true;
    }
    String base = contextPath.endsWith("/") ? contextPath.substring(0, contextPath.length() - 1) : contextPath;
    if (path.equals(base)) {
      return true;
    }
    if (!path.startsWith(base)) {
      return false;
    }
    char next = path.charAt(base.length());
    return next == '/' || next == '?' || next == '#';
  }

  public void remove(String protocol, String path) throws IllegalArgumentException {
    synchronized (lock) {
      HttpContextImpl ctx = findContext(protocol, path, true);
      if (ctx == null) {
        throw new IllegalArgumentException("cannot remove element from list");
      }
      list.remove(ctx);
      // invalidate cached lookups pointing at the removed context
      cache.values().removeIf(c -> c == ctx);
    }
  }

  public void remove(HttpContextImpl context) throws IllegalArgumentException {
    synchronized (lock) {
      for (HttpContextImpl ctx : list) {
        if (ctx.equals(context)) {
          list.remove(ctx);
          // invalidate cached lookups pointing at the removed context
          cache.values().removeIf(c -> c == context);
          return;
        }
      }
      throw new IllegalArgumentException("no such context in list");
    }
  }

}
