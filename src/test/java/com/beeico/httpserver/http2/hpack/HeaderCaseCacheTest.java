package com.beeico.httpserver.http2.hpack;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * the shared first-char case memos are the one piece of h2 decode state that
 * outlives every connection, so the idle pass needs a release that actually
 * releases: {@link Http2HeaderField#clearCaseCaches()} must report what it held,
 * leave the folding results unchanged, and force a rebuild (a cleared cache that
 * still returns the old instance did nothing). boundedness is pinned too - header
 * names are attacker controlled, and the cap is the only thing keeping a name
 * spray from growing these maps without limit.
 */
public class HeaderCaseCacheTest {

  /** both memos together: CASE_CACHE_MAX per map, twice because the fold and the encoder memo separately */
  private static final int COMBINED_CAP = 512;

  @Test
  public void memosHoldBothDirectionsAndReportTheirSize() {
    Assert.assertEquals(Http2HeaderField.normalize("content-type"), "Content-type");
    Assert.assertEquals(Http2HeaderField.lowercase("Content-Type"), "content-Type");
    int held = Http2HeaderField.clearCaseCaches();
    Assert.assertTrue(held >= 2, "the two cached names were not counted, held=" + held);
  }

  /** the memo's whole purpose is instance reuse; a hit must not re-concat */
  @Test
  public void cachedNamesComeBackAsTheSameInstance() {
    Http2HeaderField.clearCaseCaches();
    String first = Http2HeaderField.normalize("x-custom-Header");
    Assert.assertSame(Http2HeaderField.normalize("x-custom-Header"), first, "the second call missed its own memo");
    Assert.assertEquals(Http2HeaderField.clearCaseCaches(), 1, "only the fold side should hold this name");
  }

  /** the load-bearing assertion: after a clear the value must still be right AND rebuilt */
  @Test
  public void clearedCacheRebuildsTheSameValueFromScratch() {
    Http2HeaderField.clearCaseCaches();
    String before = Http2HeaderField.normalize("accept-encoding");
    Assert.assertEquals(Http2HeaderField.clearCaseCaches(), 1);
    String after = Http2HeaderField.normalize("accept-encoding");
    Assert.assertEquals(after, before, "the rebuild changed the folded name");
    Assert.assertNotSame(after, before, "the cache survived the clear: it still returns the old instance");
  }

  /**
   * names whose first char is already canonical skip the memo entirely, so a
   * clear must not be able to alter them - and they must never inflate the maps
   */
  @Test
  public void alreadyCanonicalNamesNeverEnterTheMemos() {
    Http2HeaderField.clearCaseCaches();
    Assert.assertEquals(Http2HeaderField.normalize("Content-type"), "Content-type");
    Assert.assertEquals(Http2HeaderField.lowercase("content-type"), "content-type");
    Assert.assertEquals(Http2HeaderField.clearCaseCaches(), 0, "a no-op fold must not be memoized");
  }

  @Test
  public void nameSprayIsBoundedNotClearedAway() {
    Http2HeaderField.clearCaseCaches();
    for (int i = 0; i < 900; i++) {
      Http2HeaderField.normalize("x-spray-" + i);
      Http2HeaderField.lowercase("X-Spray-" + i);
    }
    int held = Http2HeaderField.clearCaseCaches();
    Assert.assertTrue(held <= COMBINED_CAP, "the memos grew past their cap: " + held);
    Assert.assertTrue(held > 0, "a spray of names should still fill up to the cap");
  }

  @Test
  public void emptyAndPseudoNamesPassThroughTheClear() {
    Http2HeaderField.clearCaseCaches();
    Assert.assertEquals(Http2HeaderField.normalize(""), "");
    Assert.assertEquals(Http2HeaderField.normalize(":status"), ":status");
    Assert.assertNull(Http2HeaderField.normalize(null));
    Assert.assertEquals(Http2HeaderField.lowercase(":method"), ":method");
    Assert.assertEquals(Http2HeaderField.clearCaseCaches(), 0, "pseudo and empty names must not be memoized");
  }

}
