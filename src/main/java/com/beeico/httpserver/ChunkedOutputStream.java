/*
 * Copyright (c) 2005, 2023, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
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

package com.beeico.httpserver;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * a class which allows the caller to write an arbitrary
 * number of bytes to an underlying stream.
 * normal close() does not close the underlying stream
 * <p>
 * This class is buffered.
 * <p>
 * Each chunk is written in one go as :-
 * abcd\r\nxxxxxxxxxxxxxx\r\n
 * <p>
 * abcd is the chunk-size, and xxx is the chunk data
 * If the length is less than 4 chars (in size) then the buffer
 * is written with an offset.
 * Final chunk is:
 * 0\r\n\r\n
 */

class ChunkedOutputStream extends FilterOutputStream {

  private boolean closed = false;

  /* max. amount of user data per chunk */
  static final int CHUNK_SIZE = 4096;

  /* allow 4 bytes for chunk-size plus 4 for CRLFs */
  static final int OFFSET = 6; /* initial <=4 bytes for len + CRLF */

  /**
   * a single chunk at or above this size goes straight to the connection's
   * output stream: the 4KB chunks were all copied into its staging buffer
   * and never reached the writev/zero-copy path
   */
  private static final int LARGE_CHUNK_THRESHOLD = 64 * 1024;

  private int pos = OFFSET;

  private int count = 0;

  /**
   * CONNECTION-REUSED, not per response: the chunked body stream is
   * used by the connection's single writer thread and dies at close,
   * so the 4KB staging buffer is borrowed from the connection in the
   * constructor and returned in close() - this was the single largest
   * per-response allocation site in the profile (a fresh
   * CHUNK_SIZE+8 byte[] per chunked response)
   */
  private final byte[] buf;

  /**
   * set when this instance borrowed the connection's shared buffer;
   * false when the shared buffer was still held by another (stalled)
   * exchange and this one allocated privately
   */
  private final boolean borrowedSharedBuffer;

  private final HttpConnection connection;

  ExchangeImpl t;

  /* header of a full size chunk, for the zero copy large write path */
  private static final byte[] FULL_CHUNK_HEADER =
      (Integer.toHexString(CHUNK_SIZE) + "\r\n").getBytes(StandardCharsets.ISO_8859_1);

  private static final byte[] CRNL_BYTES = "\r\n".getBytes(StandardCharsets.ISO_8859_1);

  /** lowercase hex digits for writeChunk's direct digit emission */
  private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);

  ChunkedOutputStream(ExchangeImpl t, OutputStream src) {
    super(src);
    this.t = t;
    this.connection = t.getConnection();
    // borrow the connection's shared buffer; a concurrent (pipelined)
    // exchange may still hold it, in which case fall back to a private
    // allocation - correctness first, the common case is uncontended
    byte[] shared = connection.borrowChunkBuffer();
    if (shared != null) {
      buf = shared;
      borrowedSharedBuffer = true;
    } else {
      buf = new byte[CHUNK_SIZE + OFFSET + 2];
      borrowedSharedBuffer = false;
    }
  }

  @Override
  public void write(int b) throws IOException {
    if (closed) {
      throw new StreamClosedException();
    }
    buf[pos++] = (byte) b;
    count++;
    if (count == CHUNK_SIZE) {
      writeChunk();
    }
    assert count < CHUNK_SIZE;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    Objects.checkFromIndexSize(off, len, b.length);
    if (len == 0) {
      return;
    }
    if (closed) {
      throw new StreamClosedException();
    }
    if (len >= LARGE_CHUNK_THRESHOLD) {
      if (count > 0) {
        writeChunk();
      }
      writeLargeChunk(b, off, len);
      return;
    }
    int remain = CHUNK_SIZE - count;
    if (len > remain) {
      System.arraycopy(b, off, buf, pos, remain);
      count = CHUNK_SIZE;
      writeChunk();
      len -= remain;
      off += remain;
      while (len >= CHUNK_SIZE) {
        // full size chunks are written directly from the caller's
        // buffer, avoiding a copy through the internal buffer
        out.write(FULL_CHUNK_HEADER);
        out.write(b, off, CHUNK_SIZE);
        out.write(CRNL_BYTES);
        len -= CHUNK_SIZE;
        off += CHUNK_SIZE;
      }
    }
    if (len > 0) {
      System.arraycopy(b, off, buf, pos, len);
      count += len;
      pos += len;
    }
    if (count == CHUNK_SIZE) {
      writeChunk();
    }
  }

  /** emit one large chunk without copying the body through the staging buffer */
  private void writeLargeChunk(byte[] b, int off, int len) throws IOException {
    byte[] header = new byte[12];
    int start = 10;
    int value = len;
    do {
      header[--start] = HEX_DIGITS[value & 0xF];
      value >>>= 4;
    } while (value != 0);
    header[10] = '\r';
    header[11] = '\n';
    out.write(header, start, header.length - start);
    out.write(b, off, len);
    out.write(CRNL_BYTES);
  }

  /**
   * write out a chunk , and reset the pointers
   * chunk does not have to be CHUNK_SIZE bytes
   * count must == number of user bytes (<= CHUNK_SIZE)
   */
  private void writeChunk() throws IOException {
    // emit the size digits backwards into the 4-byte header slot:
    // no Integer.toHexString String + toCharArray per chunk, and the
    // loop covers the full 0..CHUNK_SIZE range (0x1000 included)
    int value = count;
    int startByte = 4;
    do {
      buf[--startByte] = HEX_DIGITS[value & 0xF];
      value >>>= 4;
    } while (value != 0);
    buf[4] = '\r';
    buf[5] = '\n';
    buf[6 + count] = '\r';
    buf[7 + count] = '\n';
    out.write(buf, startByte, 8 + count - startByte);
    count = 0;
    pos = OFFSET;
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    try {
      if (count > 0) {
        writeChunk();
      }
      /* write an empty chunk */
      writeChunk();
      // flush only when no pipelined request is waiting: the batch
      // coalesces (see FixedLengthOutputStream.close)
      if (!t.getConnection().hasBufferedInput()) {
        out.flush();
      }
      /* some clients close the connection before empty chunk is sent */
    } catch (IOException e) {
      // make the failure visible instead of silently swallowing it
      t.getServerImpl().getLogger().log(Level.DEBUG, "error writing final chunk", e);
      // the chunked response is truncated mid-stream: the connection
      // must not be reused or the client would misparse the bytes
      // that follow as the next response
      t.close = true;
    } finally {
      closed = true;
      if (borrowedSharedBuffer) {
        connection.returnChunkBuffer(buf);
      }
      t.drainOriginalInputStream();
    }
  }

  @Override
  public void flush() throws IOException {
    if (closed) {
      throw new StreamClosedException();
    }
    if (count > 0) {
      writeChunk();
    }
    out.flush();
  }

}
