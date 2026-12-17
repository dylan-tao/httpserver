package com.beeico.httpserver.internal;

import java.util.HashSet;
import java.util.Set;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * direct coverage for the negative-lookup filter in front of the
 * header-validation sets (prohibited / required / pseudo headers). A false
 * positive there would silently accept or reject an HTTP/2 field block, and
 * the empty-varargs path - the one that once produced an out-of-bounds table -
 * never occurs in production call sites.
 */
public class BloomSetTest {

  private static final String[] MEMBERS = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade"};

  @Test
  public void membersAreFound() {
    BloomSet set = BloomSet.of(MEMBERS);
    for (String member : MEMBERS) {
      Assert.assertTrue(set.contains(member), member);
    }
  }

  @Test
  public void ordinaryNonMembersAreRejected() {
    BloomSet set = BloomSet.of(MEMBERS);
    for (String other : new String[] {"host", "date", "content-length", ":method", "upgrade-insecure-requests", ""}) {
      Assert.assertFalse(set.contains(other), other);
    }
  }

  /**
   * the interesting rejection: a non-member whose hashCode bits are a subset of
   * the accumulated bloom mask passes the fast filter, so correctness rests on
   * the backing map lookup rather than the bit test
   */
  @Test
  public void bloomMaskOverlapStillFallsBackToTheExactLookup() {
    int mask = 0;
    for (String member : MEMBERS) {
      mask |= member.hashCode();
    }
    String candidate = null;
    Set<String> members = Set.of(MEMBERS);
    for (int i = 0; i < 100_000 && candidate == null; i++) {
      String probe = "x" + i;
      if (!members.contains(probe) && (mask & probe.hashCode()) == probe.hashCode()) {
        candidate = probe;
      }
    }
    Assert.assertNotNull(candidate, "no bit-overlapping probe found: the second gate went untested");
    BloomSet set = BloomSet.of(MEMBERS);
    Assert.assertTrue((mask & candidate.hashCode()) == candidate.hashCode(), "the probe must slip past the mask test");
    Assert.assertFalse(set.contains(candidate), "the exact lookup must still reject " + candidate);
  }

  /**
   * the empty set: bloomHash is 0, so every value's bit test is (0 & h) == h -
   * true only for hashCode 0. the empty string is therefore the one probe that
   * always reaches the (zero-capacity) backing table
   */
  @Test
  public void emptySetRejectsTheZeroHashCodeProbe() {
    Assert.assertEquals("".hashCode(), 0, "the empty string is the mask-piercing probe");
    BloomSet set = BloomSet.of();
    Assert.assertFalse(set.contains(""));
    Assert.assertFalse(set.contains("anything"));
  }

  @Test
  public void valuesExposesTheExactMembership() {
    BloomSet set = BloomSet.of(MEMBERS);
    Set<String> seen = new HashSet<>();
    for (String value : set.values()) {
      seen.add(value);
    }
    Assert.assertEquals(seen, Set.of(MEMBERS));
    Assert.assertEquals(BloomSet.of("only").values().iterator().next(), "only");
    Assert.assertFalse(BloomSet.of().values().iterator().hasNext());
  }

  /** the validation sets are consulted with HPACK-normalised lowercase names */
  @Test
  public void matchingIsExactNotCaseInsensitive() {
    BloomSet set = BloomSet.of(MEMBERS);
    Assert.assertFalse(set.contains("Connection"), "case folding is the caller's job");
    Assert.assertTrue(set.contains("connection"));
  }

  @Test
  public void duplicateMembersCollapse() {
    BloomSet set = BloomSet.of(":method", ":method", ":path");
    Assert.assertTrue(set.contains(":method"));
    Assert.assertTrue(set.contains(":path"));
    Set<String> seen = new HashSet<>();
    for (String value : set.values()) {
      seen.add(value);
    }
    Assert.assertEquals(seen, Set.of(":method", ":path"));
  }

}
