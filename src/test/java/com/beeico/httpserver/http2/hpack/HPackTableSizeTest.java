package com.beeico.httpserver.http2.hpack;

import java.util.ArrayList;
import java.util.List;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.http2.Http2ErrorCode;
import com.beeico.httpserver.http2.Http2Exception;

/**
 * the decoder's dynamic-table ceiling must come from the configured
 * SETTINGS_HEADER_TABLE_SIZE, not a hard-coded 4096. with a hard-coded
 * ceiling a peer honouring an advertised 8192 limit sends a legal 8192
 * Dynamic Table Size Update and gets COMPRESSION_ERROR + GOAWAY.
 */
public class HPackTableSizeTest {

  /**
   * RFC 7541 6.3 integer encoding, 5-bit prefix, base-128 low byte first.
   * 8192-31=8161=97+63*128 => 3f e1 3f
   */
  private static final byte[] SIZE_UPDATE_8192 = {(byte) 0x3f, (byte) 0xe1, 0x3f};

  /** 4096-31=4065=97+31*128 => 3f e1 1f */
  private static final byte[] SIZE_UPDATE_4096 = {(byte) 0x3f, (byte) 0xe1, 0x1f};

  @Test
  public void configuredLimitAllowsLargerUpdate() throws Http2Exception {
    HPackContext ctx = new HPackContext(8192);
    List<Http2HeaderField> out = new ArrayList<>();
    ctx.decodeInto(SIZE_UPDATE_8192, out);
    Assert.assertTrue(out.isEmpty(), "a size update emits no fields");
  }

  @Test
  public void updateBeyondConfiguredLimitRejected() {
    HPackContext ctx = new HPackContext(4096);
    List<Http2HeaderField> out = new ArrayList<>();
    try {
      ctx.decodeInto(SIZE_UPDATE_8192, out);
      Assert.fail("an 8192 update beyond the 4096 limit must be rejected");
    } catch (Http2Exception e) {
      Assert.assertEquals(e.getErrorCode(), Http2ErrorCode.COMPRESSION_ERROR);
    }
  }

  @Test
  public void defaultLimitStillAccepts4096() throws Http2Exception {
    HPackContext ctx = new HPackContext();
    List<Http2HeaderField> out = new ArrayList<>();
    ctx.decodeInto(SIZE_UPDATE_4096, out);
    Assert.assertTrue(out.isEmpty());
  }

}
