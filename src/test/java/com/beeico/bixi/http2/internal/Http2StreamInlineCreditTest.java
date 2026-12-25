package com.beeico.bixi.http2.internal;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.ConnectionStateSource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Properties;
import java.util.concurrent.Executor;

/**
 * Flow-control accounting of the reader-thread inline pre-rendered write path:
 * a failed inline frame write must leave both send windows exactly as they
 * were after refunding the unused reservation, never above it.
 */
public class Http2StreamInlineCreditTest {

  @Test
  public void inlineWriteFailureDoesNotInflateFlowControlWindows() throws Exception {
    Http2Connection connection = new Http2Connection(new StubConnectionState(), InputStream.nullInputStream(),
        OutputStream.nullOutputStream(), new NoopStreamHandler());
    try {
      long initialWindow = 1000;
      connection.sendWindow.set(initialWindow);
      HeaderMap request = HeaderMap.of(":method", "GET", ":path", "/pre", ":scheme", "http", ":authority", "localhost");
      Http2Stream stream = new Http2Stream(1, connection, request, new NoopStreamHandler());
      stream.sendWindow.set(initialWindow);
      stream.getResponseHeaders().set(":status", "200");
      stream.writeResponseHeaders(false);

      // break the frame writer without closing the connection: the next frame
      // write from Http2OutputStream.write() throws IOException
      connection.writer.shutdown();

      int bodyLen = 100;
      Assertions.assertTrue(stream.tryReserveInline(bodyLen), "inline reservation must succeed");
      Assertions.assertEquals(connection.sendWindow.get(), initialWindow - bodyLen);
      Assertions.assertEquals(stream.sendWindow.get(), initialWindow - bodyLen);

      Assertions.assertThrows(IOException.class, () -> {
        stream.outputStream.write(new byte[bodyLen]);
        stream.outputStream.flush();
      });

      stream.refundInlineCredit();
      Assertions.assertEquals(connection.sendWindow.get(), initialWindow,
          "failed inline write must not inflate the connection send window");
      Assertions.assertEquals(stream.sendWindow.get(), initialWindow,
          "failed inline write must not inflate the stream send window");
    } finally {
      connection.close();
    }
  }

  private static final class NoopStreamHandler implements Http2Connection.StreamHandler {

    @Override
    public void handleStream(Http2Stream stream, InputStream in, OutputStream out) { /* no-op callback */ }

    @Override
    public Executor getExecutor() { return Runnable::run; }

  }

  private static final class StubConnectionState implements ConnectionStateSource {

    private final ServerConfig config = ServerConfig.from(new Properties());

    private long requests;

    private long lastActivity;

    @Override
    public ServerConfig config() {
      return config;
    }

    @Override
    public boolean isSSL() { return false; }

    @Override
    public boolean isClosed() { return false; }

    @Override
    public void forceClose() { /* no-op callback */ }

    @Override
    public SSLSession getSSLSession() { return null; }

    @Override
    public long requestCount() {
      return requests;
    }

    @Override
    public void incrementRequestCount() {
      requests++;
    }

    @Override
    public long lastActivityTime() {
      return lastActivity;
    }

    @Override
    public void setLastActivityTime(long t) { lastActivity = t; }

    @Override
    public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 0); }

    @Override
    public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 0); }

  }

}
