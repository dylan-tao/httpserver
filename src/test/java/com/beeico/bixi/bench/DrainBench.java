package com.beeico.bixi.bench;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

/** count reader syscalls impact: client sends 64KB body, handler reads 0, server drains */
public class DrainBench {

  static void main(String[] a) throws Exception {
    int port = Integer.parseInt(a[0]);
    int conns = 500, warm = 50;
    byte[] head = "POST /drain HTTP/1.1\r\nHost: x\r\nContent-Length: 65536\r\nConnection: close\r\n\r\n".getBytes();
    byte[] body = new byte[65536];
    for (int i = 0; i < 65536; i++)
      body[i] = 'd';
    for (int i = 0; i < warm; i++)
      one(port, head, body);
    long t0 = System.nanoTime();
    for (int i = 0; i < conns; i++)
      one(port, head, body);
    double sec = (System.nanoTime() - t0) / 1e9;
    System.out.printf("RESULT drain64k conns=%d conn_per_s=%.0f%n", conns, conns / sec);
  }

  static void one(int port, byte[] head, byte[] body) throws IOException {
    try (Socket s = new Socket("127.0.0.1", port)) {
      s.setTcpNoDelay(true);
      OutputStream o = s.getOutputStream();
      o.write(head);
      o.write(body);
      o.flush();
      InputStream in = s.getInputStream();
      in.transferTo(java.io.OutputStream.nullOutputStream());
    } catch (IOException e) {
      throw new IOException(e);
    }
  }

}
