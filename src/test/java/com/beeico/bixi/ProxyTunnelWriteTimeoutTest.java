package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.extras.ProxyHandler;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * connection.writeTimeout applies inside a handed-off CONNECT tunnel too: a
 * client that stops reading parks the tunnel pump in a socket write, and the
 * cleaner closes the connection (which closes the upstream leg) after the
 * timeout instead of holding the tunnel forever.
 */
public class ProxyTunnelWriteTimeoutTest {

  @Test
  public void stalledTunnelWriteIsClosedAfterTimeout() throws Exception {
    ServerSocket backend = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    CountDownLatch upstreamClosed = new CountDownLatch(1);
    Thread.ofVirtual().start(() -> {
      try (Socket s = backend.accept()) {
        Thread writer = Thread.ofVirtual().start(() -> {
          byte[] chunk = new byte[64 * 1024];
          try {
            OutputStream os = s.getOutputStream();
            for (int i = 0; i < 4096; i++) {
              os.write(chunk);
            }
          } catch (IOException expected) {
            // the proxy closed the upstream leg once the tunnel stalled
          }
        });
        try {
          InputStream in = s.getInputStream();
          // wait for the tunnel's upstream leg to be closed by the proxy
          in.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException ignored) {
          // reset/close, both mean the proxy gave up on the tunnel
        } finally {
          upstreamClosed.countDown();
          writer.interrupt();
        }
      } catch (IOException e) {
        upstreamClosed.countDown();
      }
    });

    Properties props = new Properties();
    props.setProperty("request.timeout", "-1");
    props.setProperty("connection.cleanerInterval", "20ms");
    props.setProperty("connection.writeTimeout", "300ms");
    AbstractHttpServer proxy = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 50, props);
    proxy.createContext("/", new ProxyHandler() {

      @Override
      protected boolean authorizeConnect(HttpExchange exchange) {
        return true;
      }

    });
    proxy.start();
    try (Socket client = new Socket("127.0.0.1", proxy.getAddress().getPort())) {
      client.setSoTimeout(5000);
      // "localhost:PORT": the CONNECT target is parsed as a URI whose scheme
      // is the host and whose scheme-specific part is the port
      String connect = "CONNECT localhost:" + backend.getLocalPort() + " HTTP/1.1\r\nHost: localhost\r\n\r\n";
      client.getOutputStream().write(connect.getBytes(StandardCharsets.ISO_8859_1));
      client.getOutputStream().flush();
      // read only the CONNECT response head, then stop reading the tunnel body
      InputStream in = client.getInputStream();
      int state = 0;
      int b;
      StringBuilder head = new StringBuilder();
      while ((b = in.read()) != -1) {
        head.append((char) b);
        state = (b == '\r' || b == '\n') ? state + 1 : 0;
        if (state == 4) {
          break;
        }
      }
      Assertions.assertTrue(head.toString().startsWith("HTTP/1.1 200"),
          "the tunnel must be established, got: " + head.toString().split("\r\n")[0]);
      Assertions.assertTrue(upstreamClosed.await(8, TimeUnit.SECONDS),
          "the tunnel upstream leg must be closed once connection.writeTimeout ends the stalled client write");
    } finally {
      proxy.stop(0);
      backend.close();
    }
  }

}
