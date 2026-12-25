package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

import static com.beeico.bixi.http2.frame.FrameWireBytes.readInt;

/** ResetStreamFrame. */
public class ResetStreamFrame extends AbstractBaseFrame {

  /** errorCode. */
  public final Http2ErrorCode errorCode;

  /** ResetStreamFrame. */
  public ResetStreamFrame(final FrameHeader header, final Http2ErrorCode errorCode) {
    super(header);
    this.errorCode = errorCode;
  }

  /** ResetStreamFrame. */
  public ResetStreamFrame(final Http2ErrorCode errorCode, final int streamId) {
    super(new FrameHeader(4, FrameType.RST_STREAM, FrameFlag.NONE, streamId));
    this.errorCode = errorCode;
  }

  @Override
  public void writeTo(final OutputStream os) throws IOException {
    getHeader().writeTo(os);
    FrameWireBytes.writeInt(os, errorCode.getValue(), 4);
    os.flush();
  }

  static AbstractBaseFrame parse(final byte[] body, final FrameHeader frameHeader) throws Http2Exception, java.io.IOException {
    if (body.length != 4) {
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
    }
    return new ResetStreamFrame(frameHeader, Http2ErrorCode.getEnum(readInt(body, 0)));
  }

  @Override
  public byte[] encode() {
    final byte[] buffer = new byte[4];
    FrameWireBytes.writeInt(buffer, 0, errorCode.getValue(), 4);
    return FrameWireBytes.concat(List.of(getHeader().encode(), buffer));
  }

}
