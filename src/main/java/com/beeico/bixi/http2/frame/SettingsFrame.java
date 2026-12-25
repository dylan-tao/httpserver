package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** SettingsFrame. */
public class SettingsFrame extends AbstractBaseFrame {

  /** params. */
  ArrayList<SettingEntry> params = new ArrayList<>();

  /** SettingsFrame. */
  public SettingsFrame(final FrameHeader header) {
    super(header);
  }

  /** getSettingParameters. */
  public List<SettingEntry> getSettingParameters() { return params; }

  /** parse. */
  public static SettingsFrame parse(final byte[] frameBody, final FrameHeader header) throws Http2Exception {
    if (header.streamIdentifier() != 0) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR);
    }

    if (header.flags().contains(FrameFlag.ACK) && header.length() != 0) {
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
    }

    if (frameBody.length % 6 != 0) {
      throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
    }

    final SettingsFrame result = new SettingsFrame(header);
    int paramIndex = 0;

    while (paramIndex < frameBody.length) {
      final var param = SettingEntry.parse(Arrays.copyOfRange(frameBody, paramIndex, paramIndex + 6));
      if (param != null) {
        result.params.add(param);
      }
      paramIndex += 6;
    }
    return result;
  }

  @Override
  public void writeTo(final OutputStream os) throws IOException {

    final int settingBodySize = params.size() * SettingEntry.PARAMETER_SIZE;

    final FrameHeader header =
        new FrameHeader(settingBodySize, FrameType.SETTINGS, getHeader().flags(), getHeader().streamIdentifier());
    header.writeTo(os);

    for (final SettingEntry param : params) {
      param.writeTo(os);
    }
  }

}
