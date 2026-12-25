package com.beeico.bixi.http2.hpack;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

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
    Assertions.assertEquals(HeaderField.normalize("content-type"), "Content-type");
    // RFC 9113 8.2.1: h2 field names are lowercase in full, not just the first char
    Assertions.assertEquals(HeaderField.lowercase("Content-Type"), "content-type");
    int held = HeaderField.clearCaseCaches();
    Assertions.assertTrue(held >= 2, "the two cached names were not counted, held=" + held);
  }

  /** the memo's whole purpose is instance reuse; a hit must not re-concat */
  @Test
  public void cachedNamesComeBackAsTheSameInstance() {
    HeaderField.clearCaseCaches();
    String first = HeaderField.normalize("x-custom-Header");
    Assertions.assertSame(HeaderField.normalize("x-custom-Header"), first, "the second call missed its own memo");
    Assertions.assertEquals(HeaderField.clearCaseCaches(), 1, "only the fold side should hold this name");
  }

  /** the load-bearing assertion: after a clear the value must still be right AND rebuilt */
  @Test
  public void clearedCacheRebuildsTheSameValueFromScratch() {
    HeaderField.clearCaseCaches();
    String before = HeaderField.normalize("accept-encoding");
    Assertions.assertEquals(HeaderField.clearCaseCaches(), 1);
    String after = HeaderField.normalize("accept-encoding");
    Assertions.assertEquals(after, before, "the rebuild changed the folded name");
    Assertions.assertNotSame(after, before, "the cache survived the clear: it still returns the old instance");
  }

  /**
   * names whose first char is already canonical skip the memo entirely, so a
   * clear must not be able to alter them - and they must never inflate the maps
   */
  @Test
  public void alreadyCanonicalNamesNeverEnterTheMemos() {
    HeaderField.clearCaseCaches();
    Assertions.assertEquals(HeaderField.normalize("Content-type"), "Content-type");
    Assertions.assertEquals(HeaderField.lowercase("content-type"), "content-type");
    Assertions.assertEquals(HeaderField.clearCaseCaches(), 0, "a no-op fold must not be memoized");
  }

  @Test
  public void nameSprayIsBoundedNotClearedAway() {
    HeaderField.clearCaseCaches();
    for (int i = 0; i < 900; i++) {
      HeaderField.normalize("x-spray-" + i);
      HeaderField.lowercase("X-Spray-" + i);
    }
    int held = HeaderField.clearCaseCaches();
    Assertions.assertTrue(held <= COMBINED_CAP, "the memos grew past their cap: " + held);
    Assertions.assertTrue(held > 0, "a spray of names should still fill up to the cap");
  }

  @Test
  public void emptyAndPseudoNamesPassThroughTheClear() {
    HeaderField.clearCaseCaches();
    Assertions.assertEquals(HeaderField.normalize(""), "");
    Assertions.assertEquals(HeaderField.normalize(":status"), ":status");
    Assertions.assertNull(HeaderField.normalize(null));
    Assertions.assertEquals(HeaderField.lowercase(":method"), ":method");
    Assertions.assertEquals(HeaderField.clearCaseCaches(), 0, "pseudo and empty names must not be memoized");
  }

}
