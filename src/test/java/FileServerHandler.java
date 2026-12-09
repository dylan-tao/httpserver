/*
 * Copyright (c) 2005, 2017, Oracle and/or its affiliates. All rights reserved.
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

import robaho.net.httpserver.api.HeaderMap;
import robaho.net.httpserver.api.HttpExchange;
import robaho.net.httpserver.api.HttpHandler;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Implements a basic static content HTTP file server handler
 * which understands text/html, text/plain content types
 * Must be given an abs pathname to the document root.
 * Directory listings together with text + html files
 * can be served.
 */
public class FileServerHandler implements HttpHandler {

  String docroot;

  public FileServerHandler(String docroot) {
    this.docroot = docroot;
  }

  int invocation = 1;

  public void handle(HttpExchange t) throws IOException {
    HeaderMap map = t.getRequestHeaders();
    HeaderMap rmap = t.getResponseHeaders();
    URI uri = t.getRequestURI();
    String path = uri.getPath();

    // GET/HEAD never need the body; leave unread bytes to the core drain
    // path instead of materialising them into a byte[]
    t.getRequestBody().close();

    String method = t.getRequestMethod();
    if (!method.equals("GET") && !method.equals("HEAD")) {
      t.sendResponseHeaders(405, -1);
      t.close();
      return;
    }

    String ctxPath = t.getHttpContext().getPath();
    String relative = path.startsWith(ctxPath) ? path.substring(ctxPath.length()) : path;
    while (relative.startsWith("/")) {
      relative = relative.substring(1);
    }
    File f = new File(docroot, relative);
    Path filepath = Files.isSymbolicLink(f.toPath()) ? Files.readSymbolicLink(f.toPath()) : f.toPath();
    f = filepath.toFile();

    if (!f.exists()) {
      notfound(t, path);
      return;
    }

    String etag = "\"" + Long.toHexString(f.length()) + "-" + Long.toHexString(f.lastModified()) + "\"";
    if (etag.equals(map.getFirst("If-None-Match"))) {
      t.sendResponseHeaders(304, -1);
      t.close();
      return;
    }
    rmap.set("ETag", etag);
    rmap.set("Cache-Control", "public, max-age=60");

    String contentType = path.endsWith(".html") || path.endsWith(".htm") ? "text/html" : "text/plain";
    rmap.set("Content-type", contentType);

    if (method.equals("HEAD")) {
      rmap.set("Content-length", Long.toString(f.length()));
      t.sendResponseHeaders(200, -1);
      t.close();
      return;
    }

    if (f.isDirectory()) {
      if (!path.endsWith("/")) {
        moved(t);
        return;
      }
      rmap.set("Content-Type", "text/html");
      t.sendResponseHeaders(200, 0);
      String[] list = f.list();
      OutputStream os = t.getResponseBody();
      PrintStream p = new PrintStream(os);
      p.println("<h2>Directory listing for: " + path + "</h2>");
      p.println("<ul>");
      for (int i = 0; i < list.length; i++) {
        p.println("<li><a href=\"" + list[i] + "\">" + list[i] + "</a></li>");
      }
      p.println("</ul><p><hr>");
      p.flush();
      p.close();
    } else if (map.getFirst("XFixed") != null) {
      robaho.net.httpserver.extras.Sendfile.serve(t, f.toPath(), contentType);
    } else {
      t.sendResponseHeaders(200, 0);
      try (OutputStream os = t.getResponseBody(); FileInputStream fis = new FileInputStream(f)) {
        fis.transferTo(os);
      }
    }
  }

  void moved(HttpExchange t) throws IOException {
    HeaderMap req = t.getRequestHeaders();
    HeaderMap map = t.getResponseHeaders();
    URI uri = t.getRequestURI();
    String host = req.getFirst("Host");
    String location = "http://" + host + uri.getPath() + "/";
    map.set("Content-Type", "text/html");
    map.set("Location", location);
    t.sendResponseHeaders(301, -1);
    t.close();
  }

  void notfound(HttpExchange t, String p) throws IOException {
    t.getResponseHeaders().set("Content-Type", "text/html");
    t.sendResponseHeaders(404, 0);
    OutputStream os = t.getResponseBody();
    String s = "<h2>File not found</h2>";
    s = s + p + "<p>";
    os.write(s.getBytes());
    os.close();
    t.close();
  }

}
