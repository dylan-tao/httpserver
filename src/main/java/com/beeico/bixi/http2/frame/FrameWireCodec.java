package com.beeico.bixi.http2.frame;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * byte-level codec for HTTP/2 frames: big-endian integer read/write and
 * block concatenation. the frame wire format is uniformly big-endian
 * (RFC 7540 16.1), so every method here reads or writes most-significant
 * byte first
 */
public final class FrameWireCodec {

  /** EMPTY. */
  private static final byte[] EMPTY = new byte[0];

  private FrameWireCodec() {}

  /**
   * Read exactly {@code buffer.length} bytes for one frame piece. The
   * buffered-stream fast path performs exact fills without available() probes;
   * the generic loop remains for test/other streams.
   */
  public static void readFully(final InputStream inputStream, final byte[] buffer) throws IOException {
    if (buffer.length == 0) {
      return;
    }
    if (inputStream instanceof com.beeico.bixi.internal.UnsyncedBufferedInputStream buffered) {
      buffered.readFullyExact(buffer, buffer.length);
      return;
    }

    int bytesRead = 0;
    int offset = 0;
    final int length = buffer.length;
    while (bytesRead != -1 && offset < length) {
      bytesRead = inputStream.read(buffer, offset, length - offset);
      if (bytesRead != -1) {
        offset += bytesRead;
      }
    }
    if (offset == 0) {
      throw new EOFException("end of stream detected");
    }
    if (offset < length) {
      throw new EOFException("connection closed mid-frame (read " + offset + " of " + length + " bytes)");
    }
  }

  /** read a 4-byte big-endian int */
  public static int readInt(final byte[] bytes, final int off) throws IOException {
    return readInt(bytes, off, 4);
  }

  /** read a length-byte big-endian int */
  public static int readInt(final byte[] bytes, final int off, final int length) throws IOException {
    if (off + length > bytes.length) {
      throw new IOException("cannot read " + length + " bytes from offset, goes beyond array boundaries");
    }
    // unrolled for the frame-format sizes: the per-byte loop measured
    // 4.4ns vs 1.7ns/op for the fixed-width shifts (every h2 frame
    // header reads two 4-byte ints, plus stream ids and settings)
    switch (length) {
      case 4 -> {
        return ((bytes[off] & 0xff) << 24) | ((bytes[off + 1] & 0xff) << 16) | ((bytes[off + 2] & 0xff) << 8)
            | (bytes[off + 3] & 0xff);
      }
      case 3 -> {
        return ((bytes[off] & 0xff) << 16) | ((bytes[off + 1] & 0xff) << 8) | (bytes[off + 2] & 0xff);
      }
      case 2 -> {
        return ((bytes[off] & 0xff) << 8) | (bytes[off + 1] & 0xff);
      }
      case 1 -> {
        return bytes[off] & 0xff;
      }
      default -> {
        // HPACK-style variable-width integers keep the per-byte loop
        int result = 0;
        int counter = 0;
        for (int i = off + length - 1; i >= off; i--) {
          result |= (bytes[i] & 0x00ff) << (8 * counter);
          counter++;
        }
        return result;
      }
    }
  }

  /** read a length-byte big-endian long */
  public static long readLong(final byte[] bytes, final int off, final int length) throws IOException {
    if (off + length > bytes.length) {
      throw new IOException("cannot read " + length + " bytes from offset, goes beyond array boundaries");
    }
    long result = 0;
    int counter = 0;
    for (int i = off + length - 1; i >= off; i--) {
      result |= (long) (bytes[i] & 0xff) << (8 * counter);
      counter++;
    }
    return result;
  }

  /** write a value as length big-endian bytes into the buffer at pos */
  public static void writeInt(final byte[] buffer, final int pos, final int value, final int length) {
    for (int i = 0; i < length; i++) {
      buffer[i + pos] = (byte) ((value >> (8 * (length - 1 - i))) & 255);
    }
  }

  /** write a value as 4 big-endian bytes to the stream */
  public static void writeInt(final OutputStream os, final int value) throws IOException {
    writeInt(os, value, 4);
  }

  /** write a value as length big-endian bytes to the stream */
  public static void writeInt(final OutputStream os, final int value, final int length) throws IOException {
    for (int i = length - 1; i >= 0; i--) {
      os.write((byte) ((value >> (8 * i)) & 0xFF));
    }
  }

  /**
   * concatenate byte blocks into one array; a single block is returned
   * as-is (no copy)
   */
  public static byte[] concat(final List<byte[]> blocks) {
    return concat(blocks, null);
  }

  /**
   * concatenate into {@code scratch} when it is large enough; the caller
   * keeps ownership of the returned array and may reuse it next block.
   */
  public static byte[] concat(final List<byte[]> blocks, final byte[] scratch) {
    if (blocks.isEmpty()) {
      return EMPTY;
    }
    if (blocks.size() == 1) {
      return blocks.getFirst();
    }
    int totalLength = 0;
    for (final byte[] block : blocks) {
      totalLength += block.length;
    }
    final byte[] combined = scratch != null && scratch.length >= totalLength ? scratch : new byte[totalLength];
    int offset = 0;
    for (final byte[] block : blocks) {
      System.arraycopy(block, 0, combined, offset, block.length);
      offset += block.length;
    }
    return combined;
  }

}
