package com.beeico.bixi.http2.frame;

import java.io.IOException;
import java.io.OutputStream;

/** UnknownFrame. */
class UnknownFrame extends AbstractBaseFrame {

  /** the parsed body is intentionally dropped: unknown frames are ignored per RFC 7540 4.1 */
  public UnknownFrame(final FrameHeader header, byte[] body) {
    super(header);
  }

  /**
   * parse-only: unknown frames are ignored per RFC 7540 4.1 and their body is
   * not retained. fail loudly instead of silently writing a header-only frame
   * whose advertised length has no payload
   */
  @Override
  public void writeTo(OutputStream os) throws IOException {
    throw new UnsupportedOperationException("unknown frame types are parse-only and never serialized");
  }

  static AbstractBaseFrame parse(final byte[] body, final FrameHeader frameHeader) {
    return new UnknownFrame(frameHeader, body);
  }

}
