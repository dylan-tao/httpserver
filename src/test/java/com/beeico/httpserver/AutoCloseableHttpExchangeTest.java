/*
 * Copyright (c) 2019, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.beeico.httpserver;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpHandler;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.testutil.URIBuilder;

/** Ensure HttpExchange's AutoCloseable close closes both request and response streams. */
public class AutoCloseableHttpExchangeTest {

  private static final class Handler implements HttpHandler {

    private final CountDownLatch latch;

    private final AtomicBoolean closeFail;

    Handler(CountDownLatch latch, AtomicBoolean closeFail) {
      this.latch = latch;
      this.closeFail = closeFail;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      InputStream is = exchange.getRequestBody();
      try (HttpExchange e = exchange) {
        while (is.read() != -1) {
          // drain
        }
        exchange.sendResponseHeaders(200, -1);
      }
      try {
        exchange.getResponseBody().write("somedata".getBytes());
        closeFail.set(true);
      } catch (IOException expected) {
        // the exchange must have closed the response stream
      }
      latch.countDown();
    }

  }

  @Test
  public void testExchangeCloseClosesStreams() throws Exception {
    int connectionCount = 5;
    CountDownLatch latch = new CountDownLatch(connectionCount);
    AtomicBoolean closeFail = new AtomicBoolean();
    ExecutorService executor = Executors.newFixedThreadPool(connectionCount);
    HttpServer server = TestServers.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/test", new Handler(latch, closeFail));
    server.setExecutor(executor);
    server.start();
    try {
      for (int i = 0; i < connectionCount; i++) {
        URL url = URIBuilder.newBuilder().scheme("http").loopback().port(server.getAddress().getPort()).path("/test").toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try (InputStream is = connection.getInputStream()) {
          while (is.read() != -1) {
            // drain
          }
        }
      }
      Assert.assertTrue(latch.await(10, TimeUnit.SECONDS), "all exchanges must complete");
      Assert.assertFalse(closeFail.get(), "the exchange was not closed properly");
    } finally {
      server.stop(0);
      executor.shutdown();
    }
  }

}
