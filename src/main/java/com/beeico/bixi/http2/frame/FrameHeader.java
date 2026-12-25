package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.frame.FrameFlag.FlagSet;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Create a frame header object
 * @param length 24-bit unsigned integer value that specifies length of the
 *          frame
 * @param type defined as an enum FrameType, it identifies the type of the
 *          frame
 * @param flags defined as an EnumSet&lt;FrameFlag&gt;, it identifies flags associated with a
 *          particular frame
 * @param streamIdentifier 31-bit unsigned integer uniquely identifies a frame
 */
public record FrameHeader(int length, FrameType type, FlagSet flags, int streamIdentifier) {

  /** the fixed size of an HTTP/2 frame header in bytes */
  public static final int LENGTH = 9;

  @Override
  public String toString() {
    return "FrameHeader{" + "length=" + length + ", type=" + type + ", flags=" + flags + ", streamIdentifier="
        + streamIdentifier + '}';
  }

  /**
   * Parse the 9 bytes frame header to determine length, type, flags and the
   * stream identifier. frame length validation against the advertised
   * max frame size happens in FrameParser.deserialize; stream id
   * ordering in Http2Connection.processFrames
   * @param tmpBuffer 9 bytes frame header
   * @return the parsed frame header
   */
  public static FrameHeader parse(final byte[] tmpBuffer) throws java.io.IOException {
    int readIndex = 0;
    final int length = FrameWireCodec.readInt(tmpBuffer, readIndex, 3);
    readIndex += 3;

    final FrameType type = FrameType.getEnum(tmpBuffer[readIndex]);
    readIndex++;

    final FlagSet flag = FrameFlag.getEnumSet(tmpBuffer[readIndex], type);
    readIndex++;

    // RFC 7540 4.1: the reserved high bit must be ignored
    final int streamIdentifier = FrameWireCodec.readInt(tmpBuffer, readIndex) & 0x7FFFFFFF;

    return new FrameHeader(length, type, flag, streamIdentifier);
  }

  /** debug. */
  public static String debug(final byte[] header) {
    try {
      final var type = FrameType.getEnum(header[3]);
      return "length=" + FrameWireCodec.readInt(header, 0, 3) + ", type " + type + ", flags "
          + FrameFlag.getEnumSet(header[4], type) + ", stream " + FrameWireCodec.readInt(header, 5);
    } catch (Exception ex) {
      // debug/toString helper: any parse failure renders as this stub.
      // readInt throws IOException, so the catch must stay broad (the
      // REC_CATCH_EXCEPTION exclusion in the PMD ruleset documents this)
      return "<unable to parse>";
    }
  }

  /** writeTo. */
  public void writeTo(final OutputStream os) throws IOException {
    writeTo(os, length, type, flags, streamIdentifier);
  }

  /** writeTo. */
  public static void writeTo(final OutputStream os, final int length, final FrameType frameType, final FlagSet flags,
      final int streamId) throws IOException {
    // build the 9 byte header in one array and write it once: writing it
    // byte by byte crosses two stream layers per byte
    final byte[] header = new byte[9];
    encodeInto(header, length, frameType, flags, streamId);
    os.write(header);
  }

  /** encode. */
  public byte[] encode() {
    return encode(length, type, flags, streamIdentifier);
  }

  /** encode. */
  public static byte[] encode(final int length, final FrameType frameType, final FlagSet flags, final int streamId) {
    final byte[] buffer = new byte[9];
    encodeInto(buffer, length, frameType, flags, streamId);
    return buffer;
  }

  /**
   * encode into an existing byte array
   */
  public byte[] encode(final byte[] buffer) {
    encodeInto(buffer, length, type, flags, streamIdentifier);
    return buffer;
  }

  /**
   * encode a frame header into an existing buffer (at least 9 bytes):
   * avoids the 9-byte allocation of encode() when the caller already has
   * the target array (HPACK frame assembly, the locked DATA write path)
   */
  public static void encodeInto(final byte[] buffer, final int length, final FrameType frameType, final FlagSet flags,
      final int streamId) {
    FrameWireCodec.writeInt(buffer, 0, length, 3);
    buffer[3] = (byte) (frameType.value & 0xFF);
    buffer[4] = flags.value();
    FrameWireCodec.writeInt(buffer, 5, streamId, 4);
  }

}
