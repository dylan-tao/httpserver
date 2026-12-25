package com.beeico.bixi.http2.hpack;

import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * the decoder's dynamic-table ceiling must come from the configured
 * SETTINGS_HEADER_TABLE_SIZE, not a hard-coded 4096. with a hard-coded
 * ceiling a peer honouring an advertised 8192 limit sends a legal 8192
 * Dynamic Table Size Update and gets COMPRESSION_ERROR + GOAWAY.
 */
public class HpackTableSizeTest {

  /**
   * RFC 7541 6.3 integer encoding, 5-bit prefix, base-128 low byte first.
   * 8192-31=8161=97+63*128 => 3f e1 3f
   */
  private static final byte[] SIZE_UPDATE_8192 = {(byte) 0x3f, (byte) 0xe1, 0x3f};

  /** 4096-31=4065=97+31*128 => 3f e1 1f */
  private static final byte[] SIZE_UPDATE_4096 = {(byte) 0x3f, (byte) 0xe1, 0x1f};

  @Test
  public void configuredLimitAllowsLargerUpdate() throws Http2Exception {
    HpackContext ctx = new HpackContext(8192);
    List<HeaderField> out = new ArrayList<>();
    ctx.decodeInto(SIZE_UPDATE_8192, out);
    Assertions.assertTrue(out.isEmpty(), "a size update emits no fields");
  }

  @Test
  public void updateBeyondConfiguredLimitRejected() {
    HpackContext ctx = new HpackContext(4096);
    List<HeaderField> out = new ArrayList<>();
    try {
      ctx.decodeInto(SIZE_UPDATE_8192, out);
      Assertions.fail("an 8192 update beyond the 4096 limit must be rejected");
    } catch (Http2Exception e) {
      Assertions.assertEquals(e.getErrorCode(), Http2ErrorCode.COMPRESSION_ERROR);
    }
  }

  @Test
  public void defaultLimitStillAccepts4096() throws Http2Exception {
    HpackContext ctx = new HpackContext();
    List<HeaderField> out = new ArrayList<>();
    ctx.decodeInto(SIZE_UPDATE_4096, out);
    Assertions.assertTrue(out.isEmpty());
  }

}
