package com.beeico.bixi.http2.frame;

import java.io.IOException;
import java.io.OutputStream;

/** ContinuationFrame. */
public class ContinuationFrame extends AbstractBaseFrame {

  /** body. */
  private final byte[] body;

  /** ContinuationFrame. */
  public ContinuationFrame(final FrameHeader header, final byte[] body) {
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

  /** parse. */
  public static AbstractBaseFrame parse(final byte[] body, final FrameHeader frameHeader) {
    return new ContinuationFrame(frameHeader, body);
  }

  /** getHeaderBlock. */
  public byte[] getHeaderBlock() { return body; }

}
