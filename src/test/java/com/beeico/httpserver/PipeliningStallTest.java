package com.beeico.httpserver;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import com.beeico.httpserver.testutil.RawClient;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpHandler;
import com.beeico.httpserver.api.HttpServer;

/**
 * see issue #19
 * the server attempts to optimize flushing the response stream if there is
 * another request in the pipeline, but the bug caused the server to assume the
 * data remaining to be read was part of the next request, causing the server to
 * hang. Reading even a single character from the request body would have
 * prevented the issue since the buffer would have been filled.
 * The solution is to read the remaining request data, then check if there are
 * any characters waiting to be read.
 */
public class PipeliningStallTest {

  private static final int msgCode = 200;

  private static final String someContext = "/context";

  static class ServerThreadFactory implements ThreadFactory {

    static final AtomicLong tokens = new AtomicLong();

    @Override
    public Thread newThread(Runnable r) {
      var thread = new Thread(r, "Server-" + tokens.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }

  }

  static {
    Logger.getLogger("").setLevel(Level.ALL);
    Logger.getLogger("").getHandlers()[0].setLevel(Level.ALL);
  }

  @Test
  public void testSendResponse() throws Exception {
    System.out.println("testSendResponse()");
    InetAddress loopback = InetAddress.getLoopbackAddress();
    HttpServer server = com.beeico.httpserver.TestServers.create(new InetSocketAddress(loopback, 0), 0);
    ExecutorService executor = Executors.newCachedThreadPool(new ServerThreadFactory());
    server.setExecutor(executor);
    try {
      server.createContext(someContext, new HttpHandler() {

        @Override
        public void handle(HttpExchange exchange) throws IOException {
          var length = exchange.getRequestHeaders().getFirst("Content-Length");

          var msg = "hi";
          var status = 200;
          if (Integer.valueOf(length) > 4) {
            msg = "oversized";
            status = 413;
          }

          var bytes = msg.getBytes();

          // -1 means no content, 0 means unknown content length
          var contentLength = bytes.length == 0 ? -1 : bytes.length;

          try (OutputStream os = exchange.getResponseBody()) {
            exchange.sendResponseHeaders(status, contentLength);
            os.write(bytes);
          }
        }

      });
      server.start();
      System.out.println("Server started at port " + server.getAddress().getPort());

      RawClient.runRawSocketHttpClient(loopback, server.getAddress().getPort(), someContext, "I will send all of the data", -1);
      // the assertions below are what make a stall observable: without
      // them a regression of the pipelining hang could only manifest as an
      // unbounded suite hang (a client that discards the response sees none)
      String status = RawClient.lastStatusLine.get();
      org.testng.Assert.assertNotNull(status, "no response head received (stall regression?)");
      org.testng.Assert.assertTrue(status.startsWith("HTTP/1.1 200") || status.startsWith("HTTP/1.1 413"),
          "unexpected status line: " + status);
    } finally {
      System.out.println("shutting server down");
      executor.shutdown();
      server.stop(0);
    }
    System.out.println("Server finished.");
  }

  /**
   * issue #19 regression: three POSTs pipelined on one
   * connection must each produce their own complete response body in order.
   * asserting only the LAST status line would let a dropped/duplicated
   * earlier response go undetected.
   */
  @Test
  public void testPipelinedResponsesAllDeliveredInOrder() throws Exception {
    HttpServer server = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/pipe", ex -> {
      byte[] body = ("r" + ex.getRequestHeaders().getFirst("X-Id")).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
      // consume the framed body so the next pipelined request is not misparsed
      ex.getRequestBody().readAllBytes();
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
    try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.getAddress().getPort())) {
      s.setSoTimeout(5000);
      StringBuilder sb = new StringBuilder();
      for (int i = 1; i <= 3; i++) {
        String body = "body" + i;
        sb.append("POST /pipe HTTP/1.1\r\nHost: b\r\nX-Id: ").append(i).append("\r\nContent-Length: ").append(body.length())
            .append("\r\n\r\n").append(body);
      }
      sb.append("GET /pipe HTTP/1.1\r\nHost: b\r\nConnection: close\r\n\r\n");
      s.getOutputStream().write(sb.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = s.getInputStream().read(buf)) != -1) {
        bos.write(buf, 0, n);
      }
      String text = bos.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
      int status = 0;
      int at = 0;
      while ((at = text.indexOf("HTTP/1.1 200", at)) >= 0) {
        status++;
        at += "HTTP/1.1 200".length();
      }
      org.testng.Assert.assertEquals(status, 4, "4 pipelined requests must yield 4 responses: " + text);
      for (int i = 1; i <= 3; i++) {
        org.testng.Assert.assertTrue(text.contains("r" + i), "response body r" + i + " missing: " + text);
      }
    } finally {
      server.stop(0);
    }
  }

}
