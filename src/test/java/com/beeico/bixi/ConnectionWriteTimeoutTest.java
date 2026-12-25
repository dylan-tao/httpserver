package com.beeico.bixi;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * connection.writeTimeout: a blocking socket write gets no OS timeout, so a
 * peer that stops reading parks the writer until the cleaner closes the
 * connection one write-timeout after the write stopped making progress.
 * Default (-1) leaves the behaviour unchanged.
 */
public class ConnectionWriteTimeoutTest {

  private static final int BODY_BYTES = 64 * 1024 * 1024;

  private static final int SLOW_OK_BYTES = 8 * 1024 * 1024;

  private ServerLifecycle server;

  private Path sendfile;

  private final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();

  private CountDownLatch handlerDone = new CountDownLatch(1);

  @AfterEach
  void tearDown() throws IOException {
    if (server != null) {
      server.stop();
    }
    if (sendfile != null) {
      Files.deleteIfExists(sendfile);
      sendfile = null;
    }
  }

  @Test
  public void stalledWriteIsClosedAfterConfiguredTimeout() throws Exception {
    start("300ms");
    try (Socket client = openStalledClient()) {
      Assertions.assertTrue(handlerDone.await(10, TimeUnit.SECONDS),
          "cleaner must close the connection and unblock the stalled write");
      Assertions.assertNotNull(handlerFailure.get(), "the blocked write must fail once the cleaner closes the socket");
      Assertions.assertTrue(handlerFailure.get() instanceof IOException,
          "expected an IOException from the unblocked write, got: " + handlerFailure.get());
    }
  }

  @Test
  public void stalledGatherWriteIsClosedAfterTimeout() throws Exception {
    start("300ms");
    try (Socket client = openStalledClient("/chunked-large")) {
      Assertions.assertTrue(handlerDone.await(10, TimeUnit.SECONDS),
          "cleaner must also bound a stalled writev/gather write, not only buffered stream writes");
      Assertions.assertNotNull(handlerFailure.get(), "the blocked gather write must fail once the cleaner closes the socket");
    }
  }

  @Test
  public void stalledSendfileIsClosedByWriteTimeout() throws Exception {
    start("300ms");
    try (Socket client = openStalledClient("/sendfile-large")) {
      Assertions.assertTrue(handlerDone.await(10, TimeUnit.SECONDS),
          "a stalled sendfile must honor connection.writeTimeout, not only the idle baseline");
      Assertions.assertNotNull(handlerFailure.get(), "the stalled sendfile must fail once writeTimeout is hit");
    }
  }

  @Test
  public void slowButProgressingClientIsNotClosed() throws Exception {
    // the whole 8MB transfer takes longer than the 1s writeTimeout: what is
    // bounded is one stalled write call, not the total request duration
    start("1s");
    try (Socket client = new Socket("127.0.0.1", server.address().getPort())) {
      client.setSoTimeout(10_000);
      client.setReceiveBufferSize(64 * 1024);
      byte[] request =
          "GET /slow-ok HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
      client.getOutputStream().write(request);
      client.getOutputStream().flush();
      InputStream in = client.getInputStream();
      byte[] buf = new byte[64 * 1024];
      long total = 0;
      int read;
      while ((read = in.read(buf)) != -1) {
        total += read;
        Thread.sleep(10);
      }
      Assertions.assertTrue(handlerDone.await(5, TimeUnit.SECONDS));
      Assertions.assertNull(handlerFailure.get(),
          "a progressing reader must not be cut by writeTimeout: " + handlerFailure.get());
      Assertions.assertTrue(total >= SLOW_OK_BYTES, "the full body must arrive, got " + total + " bytes");
    }
  }

  @Test
  public void stalledWriteIsUnboundedByDefault() throws Exception {
    start(null);
    try (Socket client = openStalledClient()) {
      Assertions.assertFalse(handlerDone.await(1200, TimeUnit.MILLISECONDS),
          "with connection.writeTimeout unset a stalled write must not be cut by the cleaner; failure: "
              + handlerFailure.get());
      // closing the client unblocks the write the normal way, proving the
      // handler was genuinely parked in the write (not finished early)
      client.close();
      Assertions.assertTrue(handlerDone.await(10, TimeUnit.SECONDS), "closing the peer must unblock the write");
      Assertions.assertNotNull(handlerFailure.get());
    }
  }

  @Test
  public void configKeyDefaultsToUnlimitedAndRejectsZero() {
    Assertions.assertEquals(ServerConfig.from(new Properties()).getConnectionWriteTimeout(), ServerConfig.UNLIMITED);
    Properties custom = new Properties();
    custom.setProperty("connection.writeTimeout", "250ms");
    Assertions.assertEquals(ServerConfig.from(custom).getConnectionWriteTimeout(), 250L);
    Properties zero = new Properties();
    zero.setProperty("connection.writeTimeout", "0");
    Assertions.assertFalse(ServerConfig.from(zero).violations().isEmpty(), "0 is an amount, not an unlimited marker");
    Properties minimum = new Properties();
    minimum.setProperty("connection.writeTimeout", "1ms");
    Assertions.assertEquals(ServerConfig.from(minimum).getConnectionWriteTimeout(), 1L, "1ms is the accepted floor");
  }

  private void start(String writeTimeout) throws IOException {
    handlerFailure.set(null);
    handlerDone = new CountDownLatch(1);
    Properties props = new Properties();
    props.setProperty("request.timeout", "-1");
    props.setProperty("connection.cleanerInterval", "20ms");
    if (writeTimeout != null) {
      props.setProperty("connection.writeTimeout", writeTimeout);
    }
    sendfile = Files.createTempFile("bixi-write-timeout", ".bin");
    try (RandomAccessFile raf = new RandomAccessFile(sendfile.toFile(), "rw")) {
      raf.setLength(BODY_BYTES);
    }
    server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).context("/large", ex -> {
      try {
        ex.sendResponseHeaders(200, BODY_BYTES);
        try (OutputStream os = ex.getResponseBody()) {
          byte[] chunk = new byte[64 * 1024];
          int chunks = BODY_BYTES / chunk.length;
          for (int i = 0; i < chunks; i++) {
            os.write(chunk);
          }
        }
      } catch (IOException | RuntimeException e) {
        handlerFailure.set(e);
        throw e;
      } finally {
        handlerDone.countDown();
      }
    }).context("/slow-ok", ex -> {
      try {
        ex.sendResponseHeaders(200, SLOW_OK_BYTES);
        try (OutputStream os = ex.getResponseBody()) {
          byte[] chunk = new byte[64 * 1024];
          for (int i = 0; i < SLOW_OK_BYTES / chunk.length; i++) {
            os.write(chunk);
          }
        }
      } catch (IOException | RuntimeException e) {
        handlerFailure.set(e);
        throw e;
      } finally {
        handlerDone.countDown();
      }
    }).context("/sendfile-large", ex -> {
      try {
        ex.responseBody().status(200).sendFile(sendfile);
      } catch (IOException | RuntimeException e) {
        handlerFailure.set(e);
        throw e;
      } finally {
        handlerDone.countDown();
      }
    }).context("/chunked-large", ex -> {
      // chunked framing puts the chunk-size line into the buffer right before
      // the body chunk: the big write takes the writev (gather) fast path
      try {
        ex.sendResponseHeaders(200, 0);
        try (OutputStream os = ex.getResponseBody()) {
          os.write(new byte[8 * 1024 * 1024]);
        }
      } catch (IOException | RuntimeException e) {
        handlerFailure.set(e);
        throw e;
      } finally {
        handlerDone.countDown();
      }
    }).build();
    server.start();
  }

  private Socket openStalledClient() throws IOException {
    return openStalledClient("/large");
  }

  private Socket openStalledClient(String path) throws IOException {
    Socket client = new Socket("127.0.0.1", server.address().getPort());
    client.setReceiveBufferSize(4096);
    byte[] request =
        ("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
    client.getOutputStream().write(request);
    client.getOutputStream().flush();
    // never read the response: the server's send buffer fills and its write blocks
    return client;
  }

}
