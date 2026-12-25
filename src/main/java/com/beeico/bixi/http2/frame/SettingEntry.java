package com.beeico.bixi.http2.frame;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;

import java.io.IOException;
import java.io.OutputStream;

/** SettingEntry. */
public class SettingEntry {

  /** PARAMETER_SIZE. */
  static final int PARAMETER_SIZE = 6;

  /** identifier. */
  public SettingId identifier;

  /** value. */
  public long value;

  /**
   * RFC 7540 6.9.1: the initial flow-control window size, both stream and
   * connection level, unless changed by SETTINGS or WINDOW_UPDATE
   */
  public static final long INITIAL_WINDOW_SIZE = 65_535;

  /** DEFAULT_INITIAL_WINDOWSIZE. */
  public static final SettingEntry DEFAULT_INITIAL_WINDOWSIZE =
      new SettingEntry(SettingId.SETTINGS_INITIAL_WINDOW_SIZE, (int) INITIAL_WINDOW_SIZE);

  /** SettingEntry. */
  public SettingEntry() { /* no-op */ }

  /** SettingEntry. */
  public SettingEntry(final SettingId identifier, final long value) {
    this.identifier = identifier;
    this.value = value;
  }

  /** parse. */
  public static SettingEntry parse(final byte[] param) throws Http2Exception {
    try {
      if (param.length != 6) {
        throw new Http2Exception(Http2ErrorCode.FRAME_SIZE_ERROR);
      }
      final SettingEntry result = new SettingEntry();
      result.identifier = SettingId.getEnum(FrameWireCodec.readInt(param, 0, 2));
      if (result.identifier == SettingId.SETTINGS_NONE) {
        return null;
      }
      result.value = FrameWireCodec.readLong(param, 2, 4);
      if (!result.identifier.validateValue(result.value)) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
            "Invalid value for setting " + result.identifier + " " + result.value);
      }
      return result;
    } catch (IOException ex) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, ex);
    }
  }

  /** writeTo. */
  public void writeTo(final OutputStream os) throws IOException {
    FrameWireCodec.writeInt(os, identifier.getValue(), 2);
    FrameWireCodec.writeInt(os, (int) value, 4);
  }

}
