package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * h2 stream rejects must fire the listener pair with the dispatched-event
 * shape: the real :method/:path pseudo-header values and protocol HTTP/2 -
 * not a hardcoded "-" method fired before the stream's headers are looked at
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
    Recorder recorder = new Recorder();
    var server = ServerBuilder.http().port(0).config(ServerConfig.from(TestServers.h2cProperties())).listener(recorder)
        .context("/", exchange -> {
          exchange.sendResponseHeaders(200, 2);
          exchange.getResponseBody().write("ok".getBytes());
          exchange.close();
        }).build();
    server.start();
    try {
      try (H2Client client = new H2Client(server.address().getPort())) {
        int stream = client.sendRawRequest(":method", "GET", ":scheme", "http", ":path", "/echo");
        var response = client.awaitResponse(stream);
        Assertions.assertEquals(response.status(), 400);
      }
      Assertions.assertEquals(recorder.started, List.of(new Started("GET", "/echo", "HTTP/2")), "started events");
      Assertions.assertEquals(recorder.completed, List.of(new Completed("GET", "/echo", 400)), "completed events");
    } finally {
      server.stop();
    }
  }

}
