package com.beeico.bixi.http2.frame;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

public abstract class BaseFrame {

  private final FrameHeader header;

  public BaseFrame(FrameHeader header) {
    this.header = header;
  }

  public FrameHeader getHeader() { return header; }

  public abstract void writeTo(OutputStream os) throws IOException;

  public byte[] encode() {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try {
      writeTo(bos);
    } catch (IOException ignore) {}
    // parse-only frames (HEADERS/CONTINUATION/PUSH_PROMISE/PRIORITY/unknown)
    // fail loudly in writeTo: nothing serializes a parsed frame, because every
    // outbound frame is constructed directly at its send site
    return bos.toByteArray();
  }

}
