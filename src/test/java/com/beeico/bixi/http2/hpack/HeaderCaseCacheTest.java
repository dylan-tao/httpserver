package com.beeico.bixi.http2.hpack;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * the shared first-char case memos are the one piece of h2 decode state that
 * outlives every connection, so the idle pass needs a release that actually
 * releases: {@link HeaderField#clearCaseCaches()} must report what it held,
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
    Assert.assertEquals(HeaderField.normalize("content-type"), "Content-type");
    // RFC 9113 8.2.1: h2 field names are lowercase in full, not just the first char
    Assert.assertEquals(HeaderField.lowercase("Content-Type"), "content-type");
    int held = HeaderField.clearCaseCaches();
    Assert.assertTrue(held >= 2, "the two cached names were not counted, held=" + held);
  }

  /** the memo's whole purpose is instance reuse; a hit must not re-concat */
  @Test
  public void cachedNamesComeBackAsTheSameInstance() {
    HeaderField.clearCaseCaches();
    String first = HeaderField.normalize("x-custom-Header");
    Assert.assertSame(HeaderField.normalize("x-custom-Header"), first, "the second call missed its own memo");
    Assert.assertEquals(HeaderField.clearCaseCaches(), 1, "only the fold side should hold this name");
  }

  /** the load-bearing assertion: after a clear the value must still be right AND rebuilt */
  @Test
  public void clearedCacheRebuildsTheSameValueFromScratch() {
    HeaderField.clearCaseCaches();
    String before = HeaderField.normalize("accept-encoding");
    Assert.assertEquals(HeaderField.clearCaseCaches(), 1);
    String after = HeaderField.normalize("accept-encoding");
    Assert.assertEquals(after, before, "the rebuild changed the folded name");
    Assert.assertNotSame(after, before, "the cache survived the clear: it still returns the old instance");
  }

  /**
   * names whose first char is already canonical skip the memo entirely, so a
   * clear must not be able to alter them - and they must never inflate the maps
   */
  @Test
  public void alreadyCanonicalNamesNeverEnterTheMemos() {
    HeaderField.clearCaseCaches();
    Assert.assertEquals(HeaderField.normalize("Content-type"), "Content-type");
    Assert.assertEquals(HeaderField.lowercase("content-type"), "content-type");
    Assert.assertEquals(HeaderField.clearCaseCaches(), 0, "a no-op fold must not be memoized");
  }

  @Test
  public void nameSprayIsBoundedNotClearedAway() {
    HeaderField.clearCaseCaches();
    for (int i = 0; i < 900; i++) {
      HeaderField.normalize("x-spray-" + i);
      HeaderField.lowercase("X-Spray-" + i);
    }
    int held = HeaderField.clearCaseCaches();
    Assert.assertTrue(held <= COMBINED_CAP, "the memos grew past their cap: " + held);
    Assert.assertTrue(held > 0, "a spray of names should still fill up to the cap");
  }

  @Test
  public void emptyAndPseudoNamesPassThroughTheClear() {
    HeaderField.clearCaseCaches();
    Assert.assertEquals(HeaderField.normalize(""), "");
    Assert.assertEquals(HeaderField.normalize(":status"), ":status");
    Assert.assertNull(HeaderField.normalize(null));
    Assert.assertEquals(HeaderField.lowercase(":method"), ":method");
    Assert.assertEquals(HeaderField.clearCaseCaches(), 0, "pseudo and empty names must not be memoized");
  }

}
