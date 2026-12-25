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

package com.beeico.bixi;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * a class which allows the caller to write up to a defined
 * number of bytes to an underlying stream. The caller *must*
 * write the pre-defined number or else an exception will be thrown
 * and the whole request aborted.
 * normal close() does not close the underlying stream
 */

class FixedLengthOutputStream extends FilterOutputStream {

  /** remaining. */
  private long remaining;

  /** closed. */
  private boolean closed;

  /** t. */
  ExchangeImpl t;

  FixedLengthOutputStream(final ExchangeImpl t, final OutputStream src, final long len) {
    if (len < 0) {
      throw new IllegalArgumentException("Content-length: " + len);
    }
    super(src);
    this.t = t;
    this.remaining = len;
  }

  @Override
  public void write(final int b) throws IOException {
    if (closed) {
      throw new IOException("stream closed");
    }
    if (remaining == 0) {
      throw new StreamClosedException();
    }
    out.write(b);
    remaining--;
  }

  @Override
  public void write(final byte[] b, final int off, final int len) throws IOException {
    Objects.checkFromIndexSize(off, len, b.length);
    if (len == 0) {
      return;
    }
    if (closed) {
      throw new IOException("stream closed");
    }
    if (len > remaining) {
      // stream is still open, caller can retry
      throw new IOException("too many bytes to write to stream");
    }
    out.write(b, off, len);
    remaining -= len;
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    if (remaining > 0) {
      // the declared Content-Length cannot be fulfilled: never let the
      // connection be reused after a truncated response, even when the
      // handler swallows the exception
      t.close = true;
      t.close();
      throw new IOException("insufficient bytes written to stream");
    }

    // flush the response before draining, but only when no pipelined
    // request is already waiting in the input buffer: with one waiting,
    // this response coalesces with the rest of the batch (flushed when
    // the input drains, or right before the next blocking read). the
    // drain case is unaffected: a client trickling its remaining body
    // has nothing buffered, so the flush fires and unblocks it
    if (!t.getConnection().hasBufferedInput()) {
      try {
        flush();
      } catch (IOException e) {
        t.close = true;
        throw e;
      }
    }

    t.drainOriginalInputStream();
  }

  /**
   * sendfile fast path: the body reached the socket via
   * FileChannel.transferTo without passing through this stream. the
   * accounting is settled so close() completes the exchange normally
   */
  void markBodySent() {
    remaining = 0;
  }

}
