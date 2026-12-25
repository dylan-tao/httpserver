package com.beeico.bixi;
/*
 * Copyright (c) 2005, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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

import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpExchange;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Instant;
import java.time.format.DateTimeFormatter;

public class LogFilter extends AbstractFilter {

  PrintStream ps;

  DateTimeFormatter df;

  private volatile long lastSecond = -1;

  private volatile String timestamp = "";

  public LogFilter(File file) throws IOException {
    ps = new PrintStream(new BufferedOutputStream(new FileOutputStream(file)));
    df = DateTimeFormatter.ISO_INSTANT;
  }

  private String timestamp() {
    long second = System.currentTimeMillis() / 1000;
    if (lastSecond == second) {
      return timestamp;
    }
    synchronized (this) {
      if (lastSecond != second) {
        StringBuilder sb = new StringBuilder(32);
        df.formatTo(Instant.ofEpochSecond(second), sb);
        timestamp = sb.toString();
        lastSecond = second;
      }
      return timestamp;
    }
  }

  /**
   * The filter's implementation, which is invoked by the serve r
   */
  public void doFilter(HttpExchange t, AbstractFilter.Chain chain) throws IOException {
    chain.doFilter(t);
    String sb = timestamp() + " " + t.getRequestMethod() + " " + t.target().rawTarget() + " " + t.getResponseCode() + " "
        + t.getRemoteAddress();
    ps.println(sb);
  }

  public void init(AbstractHttpContext ctx) {
    // no-op
  }

  public String description() {
    return "Request logger";
  }

  public void destroy(AbstractHttpContext c) {
    ps.close();
  }

}
