package com.beeico.httpserver.http2;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerListener;

/**
 * h2 stream rejects must fire the listener pair with the dispatched-event
 * shape: the real :method/:path pseudo-header values and protocol HTTP/2 -
 * the old path hardcoded the method to "-" and fired before the stream's
 * headers were even looked at
 */
public class H2ListenerRejectionTest {

  record Started(String method, String path, String protocol) {}

  record Completed(String method, String path, int status) {}

  static final class Recorder implements ServerListener {

    final List<Started> started = new ArrayList<>();

    final List<Completed> completed = new ArrayList<>();

    @Override
    public void requestStarted(String method, String path, String protocol) {
      started.add(new Started(method, path, protocol));
    }

    @Override
    public void requestCompleted(String method, String path, int status, long elapsedNanos) {
      completed.add(new Completed(method, path, status));
    }

  }

  @Test
  public void testMissingAuthorityRejectEvents() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).listener(recorder).context("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      exchange.getResponseBody().write("ok".getBytes());
      exchange.close();
    }).build();
    server.start();
    try {
      try (H2Client client = new H2Client(((InetSocketAddress) server.address()).getPort())) {
        int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo");
        var response = client.awaitResponse(stream);
        Assert.assertEquals(response.status(), 400);
      }
      Assert.assertEquals(recorder.started, List.of(new Started("GET", "/echo", "HTTP/2")), "started events");
      Assert.assertEquals(recorder.completed, List.of(new Completed("GET", "/echo", 400)), "completed events");
    } finally {
      server.stop();
    }
  }

}
