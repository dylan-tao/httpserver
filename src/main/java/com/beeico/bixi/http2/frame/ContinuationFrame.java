package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2Exception;

import java.io.IOException;
import java.io.OutputStream;

public class ContinuationFrame extends BaseFrame {

  private final byte[] body;

  public ContinuationFrame(FrameHeader header, byte[] body) {
    super(header);
    this.body = body;
  }

  /**
   * parse-only: outbound header blocks are written by
   * HpackContext.encodeHeaderFrames (CONTINUATION splitting included). fail
   * loudly instead of silently writing a header-only frame without the block
   */
  @Override
  public void writeTo(OutputStream os) throws IOException {
    throw new UnsupportedOperationException("CONTINUATION frames are parse-only; outbound blocks use HpackContext");
  }

  public static BaseFrame parse(byte[] body, FrameHeader frameHeader) throws Http2Exception {
    return new ContinuationFrame(frameHeader, body);
  }

  public byte[] getHeaderBlock() { return body; }

}
