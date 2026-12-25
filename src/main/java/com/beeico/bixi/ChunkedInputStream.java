/*
 * Copyright (c) 2005, 2017, Oracle and/or its affiliates. All rights reserved.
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

package com.beeico.bixi;

import java.io.IOException;
import java.io.InputStream;

/** ChunkedInputStream. */
class ChunkedInputStream extends AbstractFramedInputStream {

  /** remaining. */
  private int remaining;

  /** true when a chunk header needs to be read */
  private boolean needToReadHeader = true;

  /** CR. */
  static final char CR = '\r';

  /** LF. */
  static final char LF = '\n';

  /**
   * Maximum chunk header size of 2KB + 2 bytes for CRLF
   */
  private static final int MAX_CHUNK_HEADER_SIZE = 2050;

  /**
   * scratch for the chunk-size digits: an instance field (the stream is
   * per-request) instead of a fresh char[16] per chunk header; only the
   * first lenSize entries are read, stale digits from a longer previous
   * header are never observed
   */
  private final char[] lenArr = new char[16];

  ChunkedInputStream(final ExchangeImpl t, final InputStream src) {
    super(t, src);
  }

  private int numeric(final char[] arr, final int nchars) throws IOException {
    assert arr.length >= nchars;
    // RFC 9112 4.1: chunk-size is 1*HEXDIG - an empty size field (a bare
    // CRLF line where a chunk header belongs) is malformed framing.
    // accepting it as 0 would end the body there and reinterpret the real
    // body bytes as the next pipelined request, a message-boundary
    // differential against any strict intermediary
    if (nchars == 0) {
      throw new IOException("missing chunk size");
    }
    // accumulate in a long and reject overflow: without this, a 15 digit
    // hex chunk length silently overflows int and produces a negative
    // remaining count (IndexOutOfBoundsException instead of a clean error)
    long len = 0;
    for (int i = 0; i < nchars; i++) {
      final char c = arr[i];
      final int val;
      if (c >= '0' && c <= '9') {
        val = c - '0';
      } else if (c >= 'a' && c <= 'f') {
        val = c - 'a' + 10;
      } else if (c >= 'A' && c <= 'F') {
        val = c - 'A' + 10;
      } else {
        throw new IOException("invalid chunk length");
      }
      len = len * 16 + val;
      if (len > Integer.MAX_VALUE) {
        throw new IOException("invalid chunk length (overflow)");
      }
    }
    return (int) len;
  }

  /*
   * read the chunk header line and return the chunk length
   * any chunk extensions are ignored
   */
  private int readChunkHeader() throws IOException {
    boolean gotCR = false;
    int c;
    int lenSize = 0;
    boolean endOfLen = false;
    int read = 0;

    while ((c = in.read()) != -1) {
      read++;
      if ((lenSize == lenArr.length - 1) || (read > MAX_CHUNK_HEADER_SIZE)) {
        throw new IOException("invalid chunk header");
      }
      final char ch = (char) c;
      if (gotCR) {
        if (ch != LF) {
          // a bare CR inside the chunk-size field: RFC 9112 4.1 allows
          // only hex digits, extensions and CRLF. A lenient parse (the
          // JDK one this mirrors) would glue the bytes around the CR into
          // one size ("1\r2" parsed as 0x12), desyncing from strict
          // intermediaries
          throw new IOException("bare CR in chunk header");
        }
        return numeric(lenArr, lenSize);
      }
      if (ch == CR) {
        gotCR = true;
      } else if (ch == ';') {
        endOfLen = true;
      } else if (ch == LF) {
        // RFC 9112 4.1: a chunk header line ends only with CRLF. A
        // bare LF inside the extension portion must be rejected too;
        // silently ignoring it (as the !endOfLen branch used to)
        // desyncs from a strict front proxy over the same bytes.
        throw new IOException("bare LF in chunk header");
      } else if (!endOfLen) {
        lenArr[lenSize++] = ch;
      }
    }
    throw new IOException("end of stream reading chunk header");
  }

  @Override
  protected int readImpl(final byte[] b, final int off, int len) throws IOException {
    if (eof) {
      return -1;
    }
    if (needToReadHeader) {
      remaining = readChunkHeader();
      if (remaining == 0) {
        eof = true;
        consumeTrailer();
        return -1;
      }
      needToReadHeader = false;
    }
    if (len > remaining) {
      len = remaining;
    }
    final int n = in.read(b, off, len);
    if (n > -1) {
      remaining -= n;
    }
    if (remaining == 0) {
      needToReadHeader = true;
      consumeCRLF();
    }
    if (n < 0) {
      throw new IOException("connection closed before all data received");
    }
    return n;
  }

  private void consumeCRLF() throws IOException {
    final int cr = in.read();
    if (cr != CR) {
      throw new IOException("invalid chunk end");
    }
    final int lf = in.read();
    if (lf != LF) {
      throw new IOException("invalid chunk end");
    }
  }

  /**
   * consume the line following the final zero-length chunk: either a plain
   * CRLF, or trailer field lines terminated by an empty line
   * (RFC 7230 section 4.1.2). The trailer contents are discarded.
   */
  private void consumeTrailer() throws IOException {
    int maxTrailerLines = 100;
    // per-line length cap: the line COUNT was bounded but each line's
    // length was not, so a client streaming an endless trailer line
    // (no LF) pinned the connection VT on an already-completed response
    final int maxLineLength = server.config().getRequestMaxLineSize();
    while (maxTrailerLines-- > 0) {
      if (readTrailerLine(maxLineLength)) {
        return; /* end of trailers (covers the plain CRLF case) */
      }
    }
    throw new IOException("too many chunk trailer lines");
  }

  private boolean readTrailerLine(final int maxLineLength) throws IOException {
    boolean sawCR = false;
    boolean emptyLine = true;
    int lineLength = 0;
    int c;
    while ((c = in.read()) != -1) {
      if (++lineLength > maxLineLength) {
        throw new IOException("chunk trailer line too long (limit " + maxLineLength + " bytes)");
      }
      if (sawCR) {
        if (c == LF) {
          break; /* end of line */
        }
        throw new IOException("bare CR in chunk trailer");
      }
      switch (c) {
        case CR -> sawCR = true;
        // RFC 9112 2.2: CRLF is the line terminator. A bare LF here
        // lets a strict front proxy see a different chunk boundary
        // than we do (request smuggling).
        case LF -> throw new IOException("bare LF in chunk trailer");
        default -> emptyLine = false;
      }
    }
    if (c == -1) {
      throw new IOException("end of stream reading chunk trailer");
    }
    return emptyLine;
  }

  /**
   * returns the number of bytes available to read in the current chunk
   * which may be less than the real amount, but we'll live with that
   * limitation for the moment. It only affects potential efficiency
   * rather than correctness.
   */
  @Override
  public int available() throws IOException {
    if (eof || closed) {
      return 0;
    }
    final int n = in.available();
    return Math.min(n, remaining);
  }

}
