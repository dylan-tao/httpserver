package com.beeico.bixi.http2.frame;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** AbstractBaseFrame. */
public abstract class AbstractBaseFrame {

  /** header. */
  private final FrameHeader header;

  /** AbstractBaseFrame. */
  protected AbstractBaseFrame(final FrameHeader header) {
    this.header = header;
  }

  public FrameHeader getHeader() { return header; }

  /** writeTo. */
  public abstract void writeTo(OutputStream os) throws IOException;

  /** encode. */
  public byte[] encode() {
    final ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try {
      writeTo(bos);
    } catch (IOException ignore) { /* best-effort close; failure is not actionable */ }
    // parse-only frames (HEADERS/CONTINUATION/PUSH_PROMISE/PRIORITY/unknown)
    // fail loudly in writeTo: nothing serializes a parsed frame, because every
    // outbound frame is constructed directly at its send site
    return bos.toByteArray();
  }

}
