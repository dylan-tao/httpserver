package com.beeico.bixi.http2.frame;

import java.io.IOException;
import java.io.OutputStream;

public class PushPromiseFrame extends BaseFrame {

  public PushPromiseFrame(FrameHeader header) {
    super(header);
  }

  /**
   * parse-only: server push is not implemented and this frame never carries
   * outbound bytes (its promised-stream payload is not retained). fail loudly
   * instead of silently writing a header-only frame whose advertised length
   * has no body
   */
  @Override
  public void writeTo(OutputStream os) throws IOException {
    throw new UnsupportedOperationException("PUSH_PROMISE frames are parse-only (server push is disabled)");
  }

  static BaseFrame parse(byte[] body, FrameHeader frameHeader) {
    return new PushPromiseFrame(frameHeader);
  }

}
