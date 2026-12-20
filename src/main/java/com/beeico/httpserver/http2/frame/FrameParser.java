package com.beeico.httpserver.http2.frame;

import java.io.InputStream;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.http2.Http2ErrorCode;
import com.beeico.httpserver.http2.Http2Exception;
import com.beeico.httpserver.http2.internal.Http2Connection;

public class FrameParser {

  /**
   * Deserialize one frame from the stream. {@code headerScratch} is a
   * caller-owned reusable 9-byte buffer: the reader thread calls this per
   * frame, and the per-frame allocation was pure churn. the FrameHeader
   * record itself is NOT reusable - every frame object retains its header.
   * <p>{@code config} is the connection's own server config: it sets both the frame
   * size cap and the body bucket the pool keeps arrays in, so a frame borrowed on a
   * 32KB-frame server is returned to the 32KB bucket instead of being dropped.
   */
  public static BaseFrame deserialize(InputStream inputStream, byte[] headerScratch, ServerConfig config)
      throws Http2Exception, java.io.IOException {
    int maxFrameSize = config.getHttp2MaxFrameSize();

    Http2Connection.readFully(inputStream, headerScratch);
    FrameHeader frameHeader = FrameHeader.parse(headerScratch);

    if (frameHeader.length() > maxFrameSize) {
      // the raw header bytes ride the error: a length overrun means the
      // stream is misaligned, and WHAT the 9 bytes contain (frame bytes at
      // a wrong offset? body payload? unwritten buffer?) is the entire
      // diagnosis. an empty message hid this from the multishot-race hunt
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR, "frame length " + frameHeader.length() + " exceeds "
          + maxFrameSize + "; header bytes " + java.util.HexFormat.of().formatHex(headerScratch));
    }

    // DATA is the only frame type whose body is consumed and released via
    // the pool: other bodies may be retained by the header block assembly,
    // so they get a plain allocation. a PADDED DATA frame is excluded too
    // (audit W7): its body is copyOfRange'd to a shorter array and the
    // borrowed full-size original is dropped - borrowing for it only drains
    // the pool (256 padded full frames exhaust the 4MB pool; every later
    // full frame allocates fresh). the PADDED flag is known before the body
    // is read, so padded bodies allocate directly
    boolean isUnpaddedData = frameHeader.type() == FrameType.DATA && !frameHeader.flags().contains(FrameFlag.PADDED);
    byte[] body =
        isUnpaddedData ? DataFrameBodyPool.borrow(frameHeader.length(), maxFrameSize) : new byte[frameHeader.length()];
    Http2Connection.readFully(inputStream, body);

    return switch (frameHeader.type()) {
      case HEADERS -> HeadersFrame.parse(body, frameHeader);
      case CONTINUATION -> ContinuationFrame.parse(body, frameHeader);
      case DATA -> DataFrame.parse(body, frameHeader);
      case GOAWAY -> GoAwayFrame.parse(body, frameHeader);
      case PING -> PingFrame.parse(body, frameHeader);
      case PRIORITY -> PriorityFrame.parse(body, frameHeader);
      case PUSH_PROMISE -> PushPromiseFrame.parse(body, frameHeader);
      case RST_STREAM -> ResetStreamFrame.parse(body, frameHeader);
      case SETTINGS -> SettingsFrame.parse(body, frameHeader);
      case WINDOW_UPDATE -> WindowUpdateFrame.parse(body, frameHeader);
      default -> UnknownFrame.parse(body, frameHeader);
    };
  }

}
