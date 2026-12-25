package com.beeico.bixi.internal;

import com.beeico.bixi.api.HeaderMap;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * direct coverage for {@link HeaderMap#normalize(String)}, the folding every
 * header name passes through on both the request and the response side. the
 * canonical form is first-char-upper / rest-lower, NOT Title-Case (the h1 wire
 * parser builds the same shape byte by byte in HttpRequestParser.headers, so the two must
 * not drift), and an unchanged name must not be reallocated. rejections are
 * pure too: nothing about a name is content-addressed state that could let one
 * accepted call hide a later rejected one.
 */
public class HeaderNameNormalizationTest {

  @Test
  public void foldsFirstCharUpAndEverythingElseDown() {
    Assertions.assertEquals(HeaderMap.normalize("content-type"), "Content-type");
    Assertions.assertEquals(HeaderMap.normalize("CONTENT-TYPE"), "Content-type");
    Assertions.assertEquals(HeaderMap.normalize("x-custom-Header"), "X-custom-header");
    Assertions.assertEquals(HeaderMap.normalize("sec-Websocket-Key"), "Sec-websocket-key");
  }

  @Test
  public void alreadyCanonicalNamesAreReturnedAsIs() {
    String key = "Content-type";
    Assertions.assertSame(HeaderMap.normalize(key), key, "a name needing no change must not be copied");
  }

  @Test
  public void equalContentFromDistinctObjectsAgrees() {
    for (int i = 0; i < 80; i++) {
      Assertions.assertEquals(HeaderMap.normalize(String.valueOf("x-custom-Header".toCharArray())), "X-custom-header",
          "variant " + i);
    }
  }

  /** multi-word and dash-heavy names: only index 0 may change case upward */
  @Test
  public void onlyTheFirstCharacterIsUpperCased() {
    Assertions.assertEquals(HeaderMap.normalize("a-very-long-header-name"), "A-very-long-header-name");
    Assertions.assertEquals(HeaderMap.normalize("if-none-match"), "If-none-match");
    Assertions.assertEquals(HeaderMap.normalize("aPpEnD-KEY"), "Append-key");
  }

  @Test
  public void illegalNamesAreRejectedEveryTime() {
    for (int attempt = 0; attempt < 3; attempt++) {
      Assertions.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad name"));
      Assertions.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad\rname"));
      Assertions.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad\nname"));
      Assertions.assertThrows(IllegalArgumentException.class, () -> HeaderMap.normalize("bad:name"));
    }
  }

  @Test
  public void pseudoHeadersAndEmptyNamesPassThrough() {
    Assertions.assertEquals(HeaderMap.normalize(":status"), ":status");
    Assertions.assertEquals(HeaderMap.normalize(":method"), ":method");
    Assertions.assertEquals(HeaderMap.normalize(""), "");
    Assertions.assertThrows(NullPointerException.class, () -> HeaderMap.normalize(null));
  }

  /** the map must key on the same folding, from either entry point */
  @Test
  public void mapLookupUsesTheSameFoldingAsDirectCalls() {
    HeaderMap headers = new HeaderMap(8);
    headers.set("content-Length", "12");
    Assertions.assertEquals(headers.getFirst("CONTENT-LENGTH"), "12");
    Assertions.assertEquals(headers.getFirst(HeaderMap.normalize("content-length")), "12");
    Assertions.assertEquals(headers.getFirst("Content-length"), "12");
  }

}
