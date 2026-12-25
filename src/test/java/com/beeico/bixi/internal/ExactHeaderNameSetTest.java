package com.beeico.bixi.internal;

import com.beeico.bixi.api.internal.ExactHeaderNameSet;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

/**
 * direct coverage for the negative-lookup filter in front of the
 * header-validation sets (prohibited / required / pseudo headers). A false
 * positive there would silently accept or reject an HTTP/2 field block, and
 * the empty-varargs path - the one that once produced an out-of-bounds table -
 * never occurs in production call sites.
 */
public class ExactHeaderNameSetTest {

  private static final String[] MEMBERS = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade"};

  @Test
  public void membersAreFound() {
    ExactHeaderNameSet set = ExactHeaderNameSet.of(MEMBERS);
    for (String member : MEMBERS) {
      Assertions.assertTrue(set.contains(member), member);
    }
  }

  @Test
  public void ordinaryNonMembersAreRejected() {
    ExactHeaderNameSet set = ExactHeaderNameSet.of(MEMBERS);
    for (String other : new String[] {"host", "date", "content-length", ":method", "upgrade-insecure-requests", ""}) {
      Assertions.assertFalse(set.contains(other), other);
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
    Assertions.assertNotNull(candidate, "no bit-overlapping probe found: the second gate went untested");
    ExactHeaderNameSet set = ExactHeaderNameSet.of(MEMBERS);
    Assertions.assertEquals(candidate.hashCode(), (mask & candidate.hashCode()), "the probe must slip past the mask test");
    Assertions.assertFalse(set.contains(candidate), "the exact lookup must still reject " + candidate);
  }

  /**
   * the empty set: bloomHash is 0, so every value's bit test is (0 & h) == h -
   * true only for hashCode 0. the empty string is therefore the one probe that
   * always reaches the (zero-capacity) backing table
   */
  @Test
  public void emptySetRejectsTheZeroHashCodeProbe() {
    Assertions.assertEquals("".hashCode(), 0, "the empty string is the mask-piercing probe");
    ExactHeaderNameSet set = ExactHeaderNameSet.of();
    Assertions.assertFalse(set.contains(""));
    Assertions.assertFalse(set.contains("anything"));
  }

  @Test
  public void valuesExposesTheExactMembership() {
    ExactHeaderNameSet set = ExactHeaderNameSet.of(MEMBERS);
    Set<String> seen = new HashSet<>();
    for (String value : set.values()) {
      seen.add(value);
    }
    Assertions.assertEquals(seen, Set.of(MEMBERS));
    Assertions.assertEquals(ExactHeaderNameSet.of("only").values().iterator().next(), "only");
    Assertions.assertFalse(ExactHeaderNameSet.of().values().iterator().hasNext());
  }

  /** the validation sets are consulted with HPACK-normalised lowercase names */
  @Test
  public void matchingIsExactNotCaseInsensitive() {
    ExactHeaderNameSet set = ExactHeaderNameSet.of(MEMBERS);
    Assertions.assertFalse(set.contains("Connection"), "case folding is the caller's job");
    Assertions.assertTrue(set.contains("connection"));
  }

  @Test
  public void duplicateMembersCollapse() {
    ExactHeaderNameSet set = ExactHeaderNameSet.of(":method", ":method", ":path");
    Assertions.assertTrue(set.contains(":method"));
    Assertions.assertTrue(set.contains(":path"));
    Set<String> seen = new HashSet<>();
    for (String value : set.values()) {
      seen.add(value);
    }
    Assertions.assertEquals(seen, Set.of(":method", ":path"));
  }

}
