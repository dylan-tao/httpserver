package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.internal.FrameWireBytes;

import java.io.IOException;
import java.io.OutputStream;

public class SettingEntry {

  static final int PARAMETER_SIZE = 6;

  public SettingId identifier;

  public long value;

  /**
   * RFC 7540 6.9.1: the initial flow-control window size, both stream and
   * connection level, unless changed by SETTINGS or WINDOW_UPDATE
   */
  public static final long INITIAL_WINDOW_SIZE = 65535;

  public static final SettingEntry DEFAULT_INITIAL_WINDOWSIZE =
      new SettingEntry(SettingId.SETTINGS_INITIAL_WINDOW_SIZE, (int) INITIAL_WINDOW_SIZE);

  public SettingEntry() {}

  public SettingEntry(SettingId identifier, long value) {
    this.identifier = identifier;
    this.value = value;
  }

  public static SettingEntry parse(byte[] param) throws Http2Exception {
    try {
      if (param.length != 6) {
        throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
      }
      SettingEntry result = new SettingEntry();
      result.identifier = SettingId.getEnum(FrameWireBytes.readInt(param, 0, 2));
      if (result.identifier == SettingId.SETTINGS_NONE) {
        return null;
      }
      result.value = FrameWireBytes.readLong(param, 2, 4);
      if (!result.identifier.validateValue(result.value)) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
            "Invalid value for setting " + result.identifier + " " + result.value);
      }
      return result;
    } catch (Http2Exception ex) {
      throw ex;
    } catch (Exception ex) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, ex);
    }
  }

  public void writeTo(OutputStream os) throws IOException {
    FrameWireBytes.writeInt(os, identifier.getValue(), 2);
    FrameWireBytes.writeInt(os, (int) value, 4);
  }

}
