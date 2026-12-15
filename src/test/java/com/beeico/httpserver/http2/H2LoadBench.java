package com.beeico.httpserver.http2;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-throughput h2c load generator. Unlike {@link H2Client} (built for
 * protocol-compliance tests), this client optimizes for driving the server
 * to saturation so A/B measurements are not client-bound:
 * <ul>
 * <li>request HEADERS are pre-encoded once and reused for every request</li>
 * <li>a whole multiplexed round is written then flushed ONCE (vs. a
 * syscall per frame in H2Client)</li>
 * <li>a huge SETTINGS initial window + connection WINDOW_UPDATE removes
 * all per-response flow-control frames from the hot loop</li>
 * <li>frame header/body buffers are reused; responses are counted, not
 * materialized into byte arrays</li>
 * <li>multiple independent connections run in parallel threads</li>
 * </ul>
 * Usage: H2LoadBench &lt;port&gt; &lt;count&gt; [connections] [lanes]
 */
public final class H2LoadBench {

  private static final String PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";

  private static final int MAX_WINDOW = 0x7fffffff;

  private static final int TYPE_DATA = 0x00;

  private static final int TYPE_HEADERS = 0x01;

  private static final int TYPE_RST_STREAM = 0x03;

  private static final int TYPE_SETTINGS = 0x04;

  private static final int TYPE_PING = 0x06;

  private static final int TYPE_GOAWAY = 0x07;

  private static final int TYPE_WINDOW_UPDATE = 0x08;

  private static final int FLAG_END_STREAM = 0x01;

  private static final int FLAG_ACK = 0x01;

  private static final int FLAG_END_HEADERS = 0x04;

  public static void main(String[] args) throws Exception {
    int port = Integer.parseInt(args[0]);
    int count = Integer.parseInt(args[1]);
    int connections = args.length > 2 ? Integer.parseInt(args[2]) : 4;
    int lanes = args.length > 3 ? Integer.parseInt(args[3]) : 8;

    AtomicLong total = new AtomicLong();
    AtomicLong errors = new AtomicLong();
    CountDownLatch done = new CountDownLatch(connections);
    long t0 = System.nanoTime();
    for (int c = 0; c < connections; c++) {
      int share = count / connections + (c < count % connections ? 1 : 0);
      final int myCount = share;
      Thread thread = new Thread(() -> {
        try {
          var result = runConnection(port, myCount, lanes);
          total.addAndGet(result.ok);
          errors.addAndGet(result.errors);
        } catch (IOException e) {
          e.printStackTrace();
          System.exit(2);
        } finally {
          done.countDown();
        }
      }, "h2load-" + c);
      thread.setDaemon(false);
      thread.start();
    }
    done.await();
    double sec = (System.nanoTime() - t0) / 1e9;
    long ok = total.get();
    long err = errors.get();
    System.out.printf("RESULT scenario=mux%d connections=%d ok=%d errors=%d wall_s=%.3f rps=%.0f%n", lanes, connections, ok,
        err, sec, ok / sec);
    System.exit(err == 0 ? 0 : 2);
  }

  private record Result(long ok, long errors) {}

  private static Result runConnection(int port, int count, int lanes) throws IOException {
    try (Conn c = new Conn(port, lanes)) {
      int rounds = count / lanes;
      int warmRounds = Math.min(64, rounds);
      for (int i = 0; i < warmRounds; i++) {
        c.round(lanes);
      }
      long ok = 0;
      long err = 0;
      for (int i = 0; i < rounds; i++) {
        var r = c.round(lanes);
        ok += r.ok;
        err += r.errors;
      }
      return new Result(ok, err);
    }
  }

  /** one h2 connection driven by a single thread */
  private static final class Conn implements AutoCloseable {

    private final Socket socket;

    private final OutputStream out;

    private final InputStream in;

    private final byte[] reqBlock;

    private final byte[] header = new byte[9];

    private final byte[] scratch = new byte[8192];

    private int nextStreamId = 1;

    private int pendingSettingsAck = 0;

    Conn(int port, int lanes) throws IOException {
      socket = new Socket("127.0.0.1", port);
      socket.setTcpNoDelay(true);
      out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
      in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
      reqBlock = encodeRequest("/hello");

      out.write(PREFACE.getBytes(StandardCharsets.ISO_8859_1));
      writeSettings();
      writeWindowUpdate(0, MAX_WINDOW - 65535);
      out.flush();

      // read server SETTINGS (and our SETTINGS ack) before issuing requests
      while (pendingSettingsAck < 1) {
        Frame f = readFrame();
        if (f.type == TYPE_SETTINGS && (f.flags & FLAG_ACK) == 0) {
          writeFrame(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY);
          pendingSettingsAck++;
        }
      }
      out.flush();
    }

    /**
     * issue a full multiplexed round: N requests, one flush, N responses.
     * validates each response has HEADERS with :status 200 and a DATA frame
     * carrying END_STREAM; RST_STREAM / bad status count as errors.
     */
    Result round(int lanes) throws IOException {
      int firstId = nextStreamId;
      for (int l = 0; l < lanes; l++) {
        writeFrame(TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM, nextStreamId, reqBlock);
        nextStreamId += 2;
      }
      out.flush();

      boolean[] done = new boolean[lanes];
      boolean[] good = new boolean[lanes];
      int completed = 0;
      while (completed < lanes) {
        Frame f = readFrame();
        switch (f.type) {
          case TYPE_SETTINGS:
            if ((f.flags & FLAG_ACK) == 0) {
              writeFrame(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY);
              out.flush();
            }
            break;
          case TYPE_PING:
            if ((f.flags & FLAG_ACK) == 0) {
              writeFrame(TYPE_PING, FLAG_ACK, 0, f.payload);
              out.flush();
            }
            break;
          case TYPE_WINDOW_UPDATE:
          case TYPE_GOAWAY:
            break;
          case TYPE_RST_STREAM:
            int ri = (f.streamId - firstId) / 2;
            if (ri >= 0 && ri < lanes && !done[ri]) {
              done[ri] = true;
              completed++;
            }
            break;
          case TYPE_HEADERS:
            int hi = (f.streamId - firstId) / 2;
            if (hi >= 0 && hi < lanes && !done[hi]) {
              if (isStatus200(f.payload)) {
                good[hi] = true;
              }
              if ((f.flags & FLAG_END_STREAM) != 0) {
                done[hi] = true;
                completed++;
              }
            }
            break;
          case TYPE_DATA:
            int di = (f.streamId - firstId) / 2;
            if (di >= 0 && di < lanes && !done[di] && (f.flags & FLAG_END_STREAM) != 0) {
              done[di] = true;
              completed++;
            }
            break;
          default:
            break;
        }
      }
      long ok = 0;
      long err = 0;
      for (int l = 0; l < lanes; l++) {
        if (good[l])
          ok++;
        else err++;
      }
      return new Result(ok, err);
    }

    /** :status 200 is the single indexed byte 0x88 in this server's encoder */
    private static boolean isStatus200(byte[] payload) {
      return payload.length > 0 && (payload[0] & 0xFF) == 0x88;
    }

    private void writeSettings() throws IOException {
      byte[] payload = new byte[6];
      payload[0] = 0x00; // SETTINGS_INITIAL_WINDOW_SIZE
      int w = MAX_WINDOW;
      payload[2] = (byte) (w >>> 24);
      payload[3] = (byte) (w >>> 16);
      payload[4] = (byte) (w >>> 8);
      payload[5] = (byte) w;
      writeFrame(TYPE_SETTINGS, 0, 0, payload);
    }

    private void writeWindowUpdate(int streamId, int increment) throws IOException {
      byte[] payload = new byte[4];
      payload[0] = (byte) (increment >>> 24);
      payload[1] = (byte) (increment >>> 16);
      payload[2] = (byte) (increment >>> 8);
      payload[3] = (byte) increment;
      writeFrame(TYPE_WINDOW_UPDATE, 0, streamId, payload);
    }

    private void writeFrame(int type, int flags, int streamId, byte[] payload) throws IOException {
      header[0] = (byte) (payload.length >>> 16);
      header[1] = (byte) (payload.length >>> 8);
      header[2] = (byte) payload.length;
      header[3] = (byte) type;
      header[4] = (byte) flags;
      header[5] = (byte) (streamId >>> 24);
      header[6] = (byte) (streamId >>> 16);
      header[7] = (byte) (streamId >>> 8);
      header[8] = (byte) streamId;
      out.write(header);
      out.write(payload);
    }

    private Frame readFrame() throws IOException {
      readFully(header, 9);
      int len = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
      int type = header[3] & 0xFF;
      int flags = header[4] & 0xFF;
      int streamId = ((header[5] & 0xFF) << 24) | ((header[6] & 0xFF) << 16) | ((header[7] & 0xFF) << 8) | (header[8] & 0xFF);
      streamId &= 0x7fffffff;
      byte[] payload = EMPTY;
      if (len > 0) {
        if (len > scratch.length) {
          payload = new byte[len];
          readFully(payload, len);
        } else {
          readFully(scratch, len);
          payload = Arrays.copyOf(scratch, len);
        }
      }
      return new Frame(type, flags, streamId, payload);
    }

    private void readFully(byte[] buf, int len) throws IOException {
      int off = 0;
      while (off < len) {
        int n = in.read(buf, off, len - off);
        if (n < 0) {
          throw new IOException("connection closed");
        }
        off += n;
      }
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }

  }

  private static final byte[] EMPTY = new byte[0];

  private record Frame(int type, int flags, int streamId, byte[] payload) {}

  /** pre-encode the same literal-without-indexing request H2Client sends */
  private static byte[] encodeRequest(String path) {
    byte[] method = ":method".getBytes(StandardCharsets.ISO_8859_1);
    byte[] get = "GET".getBytes(StandardCharsets.ISO_8859_1);
    byte[] scheme = ":scheme".getBytes(StandardCharsets.ISO_8859_1);
    byte[] http = "http".getBytes(StandardCharsets.ISO_8859_1);
    byte[] ppath = ":path".getBytes(StandardCharsets.ISO_8859_1);
    byte[] pathBytes = path.getBytes(StandardCharsets.ISO_8859_1);
    byte[] authority = ":authority".getBytes(StandardCharsets.ISO_8859_1);
    byte[] host = "127.0.0.1".getBytes(StandardCharsets.ISO_8859_1);
    byte[] buf = new byte[(3 + method.length + get.length) + (3 + scheme.length + http.length)
        + (3 + ppath.length + pathBytes.length) + (3 + authority.length + host.length)];
    int pos = 0;
    pos = literalPair(buf, pos, method, get);
    pos = literalPair(buf, pos, scheme, http);
    pos = literalPair(buf, pos, ppath, pathBytes);
    pos = literalPair(buf, pos, authority, host);
    return Arrays.copyOf(buf, pos);
  }

  /** literal-without-indexing, new name (0x00) + name string + value string */
  private static int literalPair(byte[] buf, int pos, byte[] name, byte[] value) {
    buf[pos++] = 0x00;
    buf[pos++] = (byte) name.length;
    System.arraycopy(name, 0, buf, pos, name.length);
    pos += name.length;
    buf[pos++] = (byte) value.length; // all literals here are < 127 bytes
    System.arraycopy(value, 0, buf, pos, value.length);
    return pos + value.length;
  }

}
