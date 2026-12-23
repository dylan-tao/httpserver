package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.internal.FrameWireBytes;

import java.io.IOException;
import java.io.OutputStream;

public class PriorityFrame extends BaseFrame {

  private int streamDependency;

  public PriorityFrame(FrameHeader header) {
    super(header);
  }

  /**
   * parse-only: this server never emits PRIORITY frames (priority scheduling
   * is not implemented). fail loudly instead of silently writing a header-only
   * frame without the 5-byte dependency/weight payload
   */
  @Override
  public void writeTo(OutputStream os) throws IOException {
    throw new UnsupportedOperationException("PRIORITY frames are parse-only (priority scheduling is not implemented)");
  }

  static BaseFrame parse(byte[] body, FrameHeader frameHeader) throws Http2Exception, java.io.IOException {
    var frame = new PriorityFrame(frameHeader);
    if (body.length != 5) {
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
    }
    var tmp = FrameWireBytes.readInt(body, 0, 4);
    // the exclusive bit (0x80000000) and the weight byte below are consumed
    // per RFC 7540 6.3 but nothing downstream uses them
    frame.streamDependency = tmp & 0x7FFFFFFF;
    if (frame.streamDependency == frameHeader.streamIdentifier()) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
    }
    return frame;
  }

}
