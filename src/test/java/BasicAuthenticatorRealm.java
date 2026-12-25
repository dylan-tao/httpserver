/*
 * Copyright (c) 2021, Oracle and/or its affiliates. All rights reserved.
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

/*
 *           with HttpURLConnection and HttpClient
 */

import com.beeico.bixi.api.AbstractBasicAuthenticator;
import com.beeico.bixi.api.FixedResponseHandler;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.testutil.URIBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.Authenticator;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;

import static java.net.http.HttpClient.Builder.NO_PROXY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class BasicAuthenticatorRealm {

  static final String REALM = "UÿU@realm"; // non-ASCII char

  static final String EXPECTED_AUTH_HEADER_VALUE = "Basic realm=\"UÿU@realm\", charset=\"UTF-8\"";

  static final InetAddress LOOPBACK_ADDR = InetAddress.getLoopbackAddress();

  @AfterEach
  public void clearDefaultAuthenticator() {
    Authenticator.setDefault(null);
  }

  @Test
  public void testURLConnection() throws Exception {
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 0);
    var handler = FixedResponseHandler.of(200, HeaderMap.of(), "");
    var context = server.createContext("/test", handler);
    var auth = new ServerAuthenticator(REALM);

    context.setAuthenticator(auth);

    try {
      server.start();
      var url = uri(server).toURL();
      var connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
      assertEquals(connection.getResponseCode(), 401);
      assertEquals(connection.getHeaderField("WWW-Authenticate"), EXPECTED_AUTH_HEADER_VALUE);
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testURLConnectionAuthenticated() throws Exception {
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 0);
    var handler = FixedResponseHandler.of(200, HeaderMap.of(), "foo");
    var context = server.createContext("/test", handler);
    var auth = new ServerAuthenticator(REALM);

    context.setAuthenticator(auth);
    Authenticator.setDefault(new ClientAuthenticator());

    try {
      server.start();
      var url = uri(server).toURL();
      var connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
      assertEquals(connection.getResponseCode(), 200);
      assertArrayEquals(connection.getInputStream().readAllBytes(), "foo".getBytes(UTF_8));
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testHttpClient() throws Exception {
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 0);
    var client = HttpClient.newBuilder().proxy(NO_PROXY).build();
    var request = HttpRequest.newBuilder(uri(server)).build();
    var handler = FixedResponseHandler.of(200, HeaderMap.of(), "foo");
    var context = server.createContext("/test", handler);
    var authenticator = new ServerAuthenticator(REALM);

    context.setAuthenticator(authenticator);

    try {
      server.start();
      var response = client.send(request, BodyHandlers.ofString(UTF_8));
      assertEquals(response.statusCode(), 401);
      assertEquals(response.headers().firstValue("WWW-Authenticate").orElseThrow(), EXPECTED_AUTH_HEADER_VALUE);
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void testHttpClientAuthenticated() throws Exception {
    var server = com.beeico.bixi.TestServers.create(new InetSocketAddress(LOOPBACK_ADDR, 0), 0);
    var request = HttpRequest.newBuilder(uri(server)).build();
    var handler = FixedResponseHandler.of(200, HeaderMap.of(), "foo");
    var context = server.createContext("/test", handler);
    var auth = new ServerAuthenticator(REALM);
    var client = HttpClient.newBuilder().proxy(NO_PROXY).authenticator(new ClientAuthenticator()).build();

    context.setAuthenticator(auth);

    try {
      server.start();
      var response = client.send(request, BodyHandlers.ofString(UTF_8));
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "foo");
    } finally {
      server.stop(0);
    }
  }

  static class ServerAuthenticator extends AbstractBasicAuthenticator {

    ServerAuthenticator(String realm) {
      super(realm);
    }

    @Override
    public boolean checkCredentials(String username, String password) {
      return getRealm().equals(realm);
    }

  }

  static class ClientAuthenticator extends java.net.Authenticator {

    @Override
    public PasswordAuthentication getPasswordAuthentication() {
      if (!getRequestingPrompt().equals(REALM)) {
        throw new RuntimeException("realm does not match");
      }
      return new PasswordAuthentication("username", "password".toCharArray());
    }

  }

  public static URI uri(AbstractHttpServer server) {
    return URIBuilder.newBuilder().scheme("http").host(server.getAddress().getAddress()).port(server.getAddress().getPort())
        .path("/test/").buildUnchecked();
  }

}
