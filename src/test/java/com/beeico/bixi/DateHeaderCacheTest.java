package com.beeico.bixi;

import com.beeico.bixi.testutil.Await;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * direct coverage for the demand-refreshed Date clock every response head
 * reads. The whole design rests on one claim: a {@code ClockValue} is
 * immutable and published as a unit, so the wire header and the header map can
 * never disagree. That is invisible to request-level tests - it needs the
 * snapshot contract hammered across a second boundary.
 */
public class DateHeaderCacheTest {

  /** RFC 9110 IMF-fixdate, always English day/month names and a literal GMT zone */
  private static final Pattern IMF_FIXDATE =
      Pattern.compile("^(Mon|Tue|Wed|Thu|Fri|Sat|Sun), (\\d{2}) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) (\\d{4}) "
          + "(\\d{2}):(\\d{2}):(\\d{2}) GMT$");

  /** the snapshot's own wall clock and its formatted Date must be the same second */
  private static void assertCoherent(DateHeaderCache.ClockValue c) {
    Assertions.assertEquals(new String(c.dateAndTimeBytes(), StandardCharsets.ISO_8859_1), c.dateAndTime(),
        "the header bytes and the header string came from different generations");
    Assertions.assertTrue(IMF_FIXDATE.matcher(c.dateAndTime()).matches(), "not an IMF-fixdate: " + c.dateAndTime());
    Instant formatted = ZonedDateTime.parse(c.dateAndTime(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
    Assertions.assertTrue(Duration.between(formatted, Instant.ofEpochMilli(c.now())).abs().toMillis() < 1_000,
        "Date " + c.dateAndTime() + " does not describe the snapshot's own instant " + c.now());
  }

  @Test
  public void snapshotIsSelfConsistent() {
    for (int i = 0; i < 5_000; i++) {
      assertCoherent(DateHeaderCache.snapshot());
    }
  }

  /**
   * the fast path returns the cached object, not a reformat: same second means
   * the identical instance (the response paths read it twice - string for the
   * header map, bytes for the wire - and rely on that being one generation)
   */
  @Test
  public void sameSecondReturnsTheIdenticalSnapshot() {
    boolean observed = false;
    for (int i = 0; i < 100 && !observed; i++) {
      DateHeaderCache.ClockValue a = DateHeaderCache.snapshot();
      DateHeaderCache.ClockValue b = DateHeaderCache.snapshot();
      if (a.now() / 1_000 == b.now() / 1_000) {
        Assertions.assertSame(b, a, "a within-second read reallocated the clock value");
        observed = true;
      }
    }
    Assertions.assertTrue(observed, "never caught two reads inside one second");
  }

  /**
   * there is no timer thread any more, so a stale second only becomes visible
   * when someone asks: the refresh must be driven by the read itself
   */
  @Test
  public void cachedSecondIsRefreshedByTheFirstReadAfterTheBoundary() throws InterruptedException {
    DateHeaderCache.ClockValue stale = DateHeaderCache.snapshot();
    Assertions.assertTrue(Await.until(3_000, () -> DateHeaderCache.snapshot() != stale),
        "the clock never advanced past " + stale.dateAndTime() + ": the on-demand refresh is broken");
    DateHeaderCache.ClockValue fresh = DateHeaderCache.snapshot();
    Assertions.assertTrue(fresh.now() / 1_000 > stale.now() / 1_000, "the snapshot instant did not move forward");
    Assertions.assertNotEquals(fresh.dateAndTime(), stale.dateAndTime(), "second-resolution Date must change with the second");
    assertCoherent(fresh);
  }

  @Test
  public void accessorAndSnapshotAgree() {
    String viaAccessor = DateHeaderCache.dateAndTime();
    DateHeaderCache.ClockValue c = DateHeaderCache.snapshot();
    Assertions.assertTrue(IMF_FIXDATE.matcher(viaAccessor).matches(), "dateAndTime() returned: " + viaAccessor);
    // the two calls may straddle a boundary, so compare instants rather than identity
    Instant a = ZonedDateTime.parse(viaAccessor, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
    Assertions.assertTrue(Duration.between(a, Instant.ofEpochMilli(c.now())).abs().toMillis() < 1_000,
        "dateAndTime() " + viaAccessor + " is more than a second from snapshot() " + c.dateAndTime());
  }

  /**
   * concurrent readers at a second boundary: single-flight means one formatter
   * publishes and the rest observe that same generation, so no thread may ever
   * pair one second's string with another's bytes
   */
  @Test
  public void concurrentReadersNeverSeeAMixedGeneration() throws InterruptedException {
    int threads = 8;
    List<Thread> workers = new ArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    List<Set<String>> observed = new ArrayList<>();
    long[] samples = new long[threads];
    Instant windowStart = Instant.now();
    for (int t = 0; t < threads; t++) {
      Set<String> dates = new HashSet<>();
      observed.add(dates);
      int slot = t;
      Thread worker = Thread.ofVirtual().start(() -> {
        long count = 0;
        try {
          long until = System.currentTimeMillis() + 1_500;
          do {
            DateHeaderCache.ClockValue c = DateHeaderCache.snapshot();
            if (!new String(c.dateAndTimeBytes(), StandardCharsets.ISO_8859_1).equals(c.dateAndTime())) {
              failure.compareAndSet(null, new AssertionError("one snapshot paired two generations: " + c));
            }
            dates.add(c.dateAndTime());
            count++;
          } while (System.currentTimeMillis() < until);
        } catch (Throwable e) {
          failure.compareAndSet(null, e);
        }
        samples[slot] = count;
      });
      workers.add(worker);
    }
    for (Thread worker : workers) {
      worker.join(30_000);
      Assertions.assertFalse(worker.isAlive(), "a clock reader never finished");
    }
    Instant windowEnd = Instant.now();
    Assertions.assertNull(failure.get(), "a concurrent reader failed: " + failure.get());

    long total = 0;
    Set<String> distinct = new HashSet<>();
    for (int t = 0; t < threads; t++) {
      total += samples[t];
      distinct.addAll(observed.get(t));
    }
    Assertions.assertTrue(total > 100_000, "the readers barely sampled: " + total);
    // the cache exists to bound formatting: hammering for ~1.5s may only ever
    // see the handful of second-resolutions that elapsed
    Assertions.assertTrue(distinct.size() <= 5,
        "the boundary produced " + distinct.size() + " distinct Dates in ~1.5s: " + distinct);
    // every Date a reader saw must fall inside the actual sampling window
    // (allowing one second for IMF-fixdate truncation at the lower bound and
    // one clock tick at the upper); a frozen/stale cache from before the
    // window would still be caught, but delayed virtual-thread scheduling
    // that stretches the window must not be mistaken for staleness
    Instant earliest = windowStart.minusSeconds(1);
    Instant latest = windowEnd.plusSeconds(1);
    for (String date : distinct) {
      Assertions.assertTrue(IMF_FIXDATE.matcher(date).matches(), "a reader saw: " + date);
      Instant formatted = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      Assertions.assertTrue(!formatted.isBefore(earliest) && !formatted.isAfter(latest),
          "stale Date on the wire: " + date + " outside [" + earliest + ", " + latest + "]");
    }
  }

}
