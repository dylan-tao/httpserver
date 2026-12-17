package com.beeico.httpserver.http2.hpack;

import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.http2.Http2ErrorCode;
import com.beeico.httpserver.http2.Http2Exception;

/**
 * P0 HPACK accounting regressions: the dynamic table size must count UTF-8
 * wire bytes (RFC 7541 4.1), and the advertised SETTINGS_MAX_HEADER_LIST_SIZE
 * must be enforced against the DECODED field list, not the compressed block.
 */
public class HPackSizeAccountingTest {

  private static Http2HeaderField field(String name, String value) {
    Http2HeaderField f = new Http2HeaderField();
    f.setName(name, name);
    f.setValue(value);
    return f;
  }

  /**
   * table limit 68: entries ("a","中")=36 bytes (1+3+32) and ("b","中")=36
   * and ("c","x")=34. byte accounting evicts a, then b, leaving only c.
   * UTF-16 accounting (String.length()) sizes the multibyte entries 34/34,
   * keeps b after adding c, and lands on b at index 62
   */
  @Test
  public void dynamicTableCountsUtf8Bytes() {
    HPackContext ctx = new HPackContext(68);
    ctx.addHeaderField(field("a", "中"));
    ctx.addHeaderField(field("b", "中"));
    ctx.addHeaderField(field("c", "x"));
    Assert.assertEquals(ctx.getHeaderField(62).getName(), "c",
        "dynamic table size must count UTF-8 wire bytes, not UTF-16 code units");
  }

  /**
   * the decoded-size limit surfaces ENHANCE_YOUR_CALM once exceeded. it is
   * recorded rather than thrown from addHeaderField so the HPACK block still
   * decodes to its end (the dynamic table is connection-wide state)
   */
  @Test
  public void decodedHeaderListLimitEnforced() {
    HeaderFieldList list = new HeaderFieldList(80);
    try {
      list.addHeaderField(field("a", "x")); // 35 bytes
      list.addHeaderField(field("b", "a".repeat(60))); // 93 bytes -> 128 total
      list.validate();
      Assert.fail("decoded header list over the limit must be rejected");
    } catch (Http2Exception e) {
      Assert.assertEquals(e.getErrorCode(), Http2ErrorCode.ENHANCE_YOUR_CALM);
    }
  }

  /**
   * a field that compresses below the limit but decodes above it must be
   * rejected: the raw block is 64 bytes, the decoded field 93. the block still
   * decodes fully - only validate() reports it
   */
  @Test
  public void decodedSizeEnforcedBeyondCompressedBlock() throws Http2Exception {
    byte[] block = literal("a", "a".repeat(60));
    Assert.assertTrue(block.length < 80, "the compressed block must sit under the limit");
    HPackContext ctx = new HPackContext(4096);
    HeaderFieldList list = new HeaderFieldList(80);
    list.reset();
    ctx.decodeInto(block, list);
    try {
      list.validate();
      Assert.fail("a decoded list over the limit must be rejected even when compressed");
    } catch (Http2Exception e) {
      Assert.assertEquals(e.getErrorCode(), Http2ErrorCode.ENHANCE_YOUR_CALM);
    }
  }

  /** literal-without-indexing, no Huffman, plain length-prefixed pairs */
  private static byte[] literal(String name, String value) {
    byte[] n = name.getBytes(StandardCharsets.US_ASCII);
    byte[] v = value.getBytes(StandardCharsets.US_ASCII);
    byte[] block = new byte[1 + 1 + n.length + 1 + v.length];
    int i = 0;
    block[i++] = 0x00;
    block[i++] = (byte) n.length;
    System.arraycopy(n, 0, block, i, n.length);
    i += n.length;
    block[i++] = (byte) v.length;
    System.arraycopy(v, 0, block, i, v.length);
    return block;
  }

}
