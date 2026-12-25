package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.HttpsExchange;
import com.beeico.bixi.api.AbstractHttpsParameters;
import com.beeico.bixi.testutil.SimpleSSLContext;
import com.beeico.bixi.testutil.URIBuilder;
import org.junit.jupiter.api.Test;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URISyntaxException;
import java.net.URL;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SSLSessionTest {

  volatile boolean hasSslSession = false;

  @Test
  public void TestHasSslSession() throws IOException, URISyntaxException {
    int port = 8443;

    var httpsServer = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress(port), 8192);
    var ctx = new SimpleSSLContext().get();
    httpsServer.setHttpsConfigurator(new MyHttpsConfigurator(ctx));
    httpsServer.createContext("/test", (HttpExchange he) -> {
      var sslSession = ((HttpsExchange) he).getSSLSession();
      hasSslSession = sslSession != null;
      he.sendResponseHeaders(200, 0);
      try (var os = he.getResponseBody()) {
        os.write("Hello".getBytes());
      }
    });
    httpsServer.start();
    try {
      URL url =
          URIBuilder.newBuilder().scheme("https").loopback().port(httpsServer.getAddress().getPort()).path("/test").toURL();
      HttpsURLConnection urlc = (HttpsURLConnection) url.openConnection(Proxy.NO_PROXY);
      urlc.setSSLSocketFactory(ctx.getSocketFactory());
      urlc.setHostnameVerifier(new DummyVerifier());
      urlc.getInputStream().readAllBytes();
      assertEquals(urlc.getResponseCode(), 200);
    } finally {
      httpsServer.stop(0);
    }
    assertTrue(hasSslSession);
  }

  static class MyHttpsConfigurator extends HttpsConfigurator {

    public MyHttpsConfigurator(SSLContext context) {
      super(context);
    }

    @Override
    public void configure(AbstractHttpsParameters params) {
      super.configure(params);
    }

  }

  public static class DummyVerifier implements HostnameVerifier {

    @Override
    public boolean verify(String s, SSLSession s1) {
      return true;
    }

  }

}
