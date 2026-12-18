package com.beeico.httpserver.internal;

import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HeaderMap;

/**
 * direct coverage for {@link HeaderMap#normalize(String)}, the folding every
 * header name passes through on both the request and the response side. the
 * canonical form is first-char-upper / rest-lower, NOT Title-Case (the h1 wire
 * parser builds the same shape byte by byte in Request.headers, so the two must
 * not drift), and an unchanged name must not be reallocated. rejections are
 * pure too: nothing about a name is content-addressed state that could let one
 * accepted call hide a later rejected one.
 */
public class HeaderNameNormalizationTest {

  @Test
  public void foldsFirstCharUpAndEverythingElseDown() {
    Assert.assertEquals(HeaderMap.normalize("content-type"), "Content-type");
    Assert.assertEquals(HeaderMap.normalize("CONTENT-TYPE"), "Content-type");
    Assert.assertEquals(HeaderMap.normalize("x-custom-Header"), "X-custom-header");
    Assert.assertEquals(HeaderMap.normalize("sec-Websocket-Key"), "Sec-websocket-key");
  }

  @Test
  public void alreadyCanonicalNamesAreReturnedAsIs() {
    String key = "Content-type";
    Assert.assertSame(HeaderMap.normalize(key), key, "a name needing no change must not be copied");
  }

  @Test
  public void equalContentFromDistinctObjectsAgrees() {
    for (int i = 0; i < 80; i++) {
      Assert.assertEquals(HeaderMap.normalize(String.valueOf("x-custom-Header".toCharArray())), "X-custom-header",
          "variant " + i);
    }
  }

  /** multi-word and dash-heavy names: only index 0 may change case upward */
  @Test
  public void onlyTheFirstCharacterIsUpperCased() {
    Assert.assertEquals(HeaderMap.normalize("a-very-long-header-name"), "A-very-long-header-name");
    Assert.assertEquals(HeaderMap.normalize("if-none-match"), "If-none-match");
    Assert.assertEquals(HeaderMap.normalize("aPpEnD-KEY"), "Append-key");
  }

  @Test
  public void illegalNamesAreRejectedEveryTime() {
    for (int attempt = 0; attempt < 3; attempt++) {
      Assert.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad name"));
      Assert.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad\rname"));
      Assert.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad\nname"));
      Assert.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad:name"));
    }
  }

  @Test
  public void pseudoHeadersAndEmptyNamesPassThrough() {
    Assert.assertEquals(HeaderMap.normalize(":status"), ":status");
    Assert.assertEquals(HeaderMap.normalize(":method"), ":method");
    Assert.assertEquals(HeaderMap.normalize(""), "");
    Assert.assertThrows(NullPointerException.class, () -> HeaderMap.normalize(null));
  }

  /** the map must key on the same folding, from either entry point */
  @Test
  public void mapLookupUsesTheSameFoldingAsDirectCalls() {
    HeaderMap headers = new HeaderMap(8);
    headers.set("content-Length", "12");
    Assert.assertEquals(headers.getFirst("CONTENT-LENGTH"), "12");
    Assert.assertEquals(headers.getFirst(HeaderMap.normalize("content-length")), "12");
    Assert.assertEquals(headers.getFirst("Content-length"), "12");
  }

}
