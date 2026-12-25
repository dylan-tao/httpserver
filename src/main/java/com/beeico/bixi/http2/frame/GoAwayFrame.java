package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;

import java.io.IOException;
import java.io.OutputStream;

/** GoAwayFrame. */
public class GoAwayFrame extends AbstractBaseFrame {

  /** errorCode. */
  public final Http2ErrorCode errorCode;

  /** lastSeenStream. */
  public final int lastSeenStream;

  /** GoAwayFrame. */
  public GoAwayFrame(final FrameHeader header, final Http2ErrorCode errorCode, final int lastSeenStream) {
    super(header);
    this.errorCode = errorCode;
    this.lastSeenStream = lastSeenStream;
  }

  /** GoAwayFrame. */
  public GoAwayFrame(final Http2ErrorCode errorCode, final int lastSeenStream) {
    this(new FrameHeader(8, FrameType.GOAWAY, FrameFlag.NONE, 0), errorCode, lastSeenStream);
  }

  @Override
  public void writeTo(final OutputStream os) throws IOException {
    getHeader().writeTo(os);
    FrameWireBytes.writeInt(os, lastSeenStream);
    FrameWireBytes.writeInt(os, errorCode.getValue());
  }

  /** parse. */
  public static AbstractBaseFrame parse(final byte[] body, final FrameHeader frameHeader) throws Http2Exception {
    if (frameHeader.streamIdentifier() != 0) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
    }
    if (body.length < 8) {
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
    }
    try {
      // mask the reserved bit (RFC 7540 6.8: it MUST be ignored):
      // unmasked, a set bit made the id negative, so the GOAWAY drain
      // guard (streamId > clientGoawayStreamId) never fired and the
      // server kept dispatching streams the peer promised not to open
      final var lastSeenStream = FrameWireBytes.readInt(body, 0, 4) & 0x7FFFFFFF;
      final var errorCode = FrameWireBytes.readInt(body, 4, 4);
      var code = Http2ErrorCode.getEnum(errorCode);
      if (code.getValue() != errorCode) {
        // unknown error code: RFC 7540 7 allows treating it as
        // INTERNAL_ERROR. the getEnum fallback returns NO_ERROR, which
        // would turn a future or hostile error code into a graceful
        // drain instead of a connection teardown
        code = Http2ErrorCode.INTERNAL_ERROR;
      }
      return new GoAwayFrame(frameHeader, code, lastSeenStream);
    } catch (IOException e) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, e);
    }
  }

}
