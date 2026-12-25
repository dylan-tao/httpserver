package com.beeico.bixi.internal;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * direct coverage for the writev wrapper on the h1 response path. The contract
 * worth testing is the one the idle cleaner depends on: the activity stamp
 * rides progress only (a socket that accepts nothing must not look busy), and
 * the wrapper must never be the thing that closes the socket.
 */
public class ActivityTrackingChannelTest {

  /** records what the slice forwards, with a scriptable acceptance count */
  static final class FakeChannel implements GatheringByteChannel {

    final List<String> calls = new ArrayList<>();

    final List<Integer> accepted = new ArrayList<>();

    long nextReturn = 7;

    boolean open = true;

    @Override
    public int write(ByteBuffer src) throws IOException {
      calls.add("single:" + remaining(src));
      int n = (int) Math.min(nextReturn, Integer.MAX_VALUE);
      accepted.add(n);
      src.position(src.position() + Math.min(n, remaining(src)));
      return n;
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      StringBuilder sb = new StringBuilder("gathered:");
      for (int i = offset; i < offset + length; i++) {
        sb.append(remaining(srcs[i])).append(',');
      }
      calls.add(sb.toString());
      accepted.add((int) nextReturn);
      return nextReturn;
    }

    @Override
    public long write(ByteBuffer[] srcs) throws IOException {
      return write(srcs, 0, srcs.length);
    }

    @Override
    public boolean isOpen() { return open; }

    @Override
    public void close() {
      open = false;
    }

    private static int remaining(ByteBuffer b) {
      return b == null ? -1 : b.remaining();
    }

  }

  /** a plain channel: exercises the documented cast to GatheringByteChannel */
  static final class PlainChannel implements WritableByteChannel {

    boolean open = true;

    @Override
    public int write(ByteBuffer src) {
      return src.remaining();
    }

    @Override
    public boolean isOpen() { return open; }

    @Override
    public void close() {
      open = false;
    }

  }

  @Test
  public void progressStampsActivityOncePerCall() throws IOException {
    FakeChannel channel = new FakeChannel();
    AtomicInteger stamps = new AtomicInteger();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, stamps::incrementAndGet);

    Assertions.assertEquals(slice.write(ByteBuffer.wrap(new byte[9])), 7, "the delegate count is passed through");
    Assertions.assertEquals(stamps.get(), 1, "one write is one stamp, however many bytes it moved");
  }

  /**
   * the stall case: a full send buffer makes the socket return 0. stamping
   * there would let a client that never reads keep the connection out of the
   * idle cleaner's reach indefinitely
   */
  @Test
  public void acceptedNothingLeavesTheClockAlone() throws IOException {
    FakeChannel channel = new FakeChannel();
    channel.nextReturn = 0;
    AtomicInteger stamps = new AtomicInteger();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, stamps::incrementAndGet);

    Assertions.assertEquals(slice.write(ByteBuffer.wrap(new byte[4])), 0);
    Assertions.assertEquals(stamps.get(), 0, "no progress must not count as activity");
    Assertions.assertEquals(slice.write(new ByteBuffer[] {ByteBuffer.wrap(new byte[4])}), 0L);
    Assertions.assertEquals(stamps.get(), 0);
  }

  @Test
  public void nullStampIsTolerated() throws IOException {
    FakeChannel channel = new FakeChannel();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, null);
    Assertions.assertEquals(slice.write(ByteBuffer.wrap(new byte[3])), 7);
    Assertions.assertEquals(slice.write(new ByteBuffer[] {ByteBuffer.allocate(3)}), 7L);
  }

  /** the response head + body writev passes a window into a reused array */
  @Test
  public void gatheringWriteForwardsTheWindowNotTheWholeArray() throws IOException {
    FakeChannel channel = new FakeChannel();
    AtomicInteger stamps = new AtomicInteger();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, stamps::incrementAndGet);

    ByteBuffer[] bufs = {ByteBuffer.allocate(1), ByteBuffer.allocate(2), ByteBuffer.allocate(3), ByteBuffer.allocate(4)};
    Assertions.assertEquals(slice.write(bufs, 1, 2), 7L);
    Assertions.assertEquals(channel.calls, List.of("gathered:2,3,"), "offset/length must reach the delegate unchanged");
    Assertions.assertEquals(stamps.get(), 1, "a multi-buffer write is a single activity event");
  }

  @Test
  public void fullArrayWriteRoutesThroughTheWindowedCall() throws IOException {
    FakeChannel channel = new FakeChannel();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, () -> {});
    ByteBuffer[] bufs = {ByteBuffer.allocate(5), ByteBuffer.allocate(6)};
    Assertions.assertEquals(slice.write(bufs), 7L);
    Assertions.assertEquals(channel.calls, List.of("gathered:5,6,"));
  }

  @Test
  public void closeIsDeliberatelyInert() throws IOException {
    FakeChannel channel = new FakeChannel();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, () -> {});
    Assertions.assertTrue(slice.isOpen());
    slice.close();
    Assertions.assertTrue(channel.open, "the slice borrows the socket: closing it here would race the exchange lifecycle");
    Assertions.assertTrue(slice.isOpen());
    Assertions.assertEquals(slice.write(ByteBuffer.allocate(1)), 7, "the wrapper stays usable after close()");
  }

  @Test
  public void openStateFollowsTheDelegate() {
    FakeChannel channel = new FakeChannel();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, () -> {});
    channel.close();
    Assertions.assertFalse(slice.isOpen(), "isOpen must reflect the delegate, not the wrapper");
  }

  /**
   * documented as socket-channel-only: wrapping a channel that cannot gather
   * must fail loudly at the write rather than silently dropping body buffers
   */
  @Test
  public void nonGatheringChannelFailsFast() throws IOException {
    PlainChannel plain = new PlainChannel();
    AtomicInteger stamps = new AtomicInteger();
    GatheringByteChannel slice = ActivityTrackingChannel.of(plain, stamps::incrementAndGet);
    ByteBuffer[] bufs = {ByteBuffer.allocate(2), ByteBuffer.allocate(2)};
    Assertions.assertThrows(ClassCastException.class, () -> slice.write(bufs, 0, bufs.length));
    Assertions.assertEquals(stamps.get(), 0);
    // the single-buffer path needs no gathering ability
    Assertions.assertEquals(slice.write(ByteBuffer.allocate(2)), 2);
    Assertions.assertEquals(stamps.get(), 1);
    Assertions.assertTrue(plain.open);
  }

  @Test
  public void positionAdvanceBelongsToTheDelegate() throws IOException {
    FakeChannel channel = new FakeChannel();
    GatheringByteChannel slice = ActivityTrackingChannel.of(channel, () -> {});
    ByteBuffer buf = ByteBuffer.allocate(9);
    slice.write(buf);
    Assertions.assertEquals(channel.accepted, List.of(7));
    Assertions.assertEquals(buf.position(), 7, "the slice must not fabricate progress the socket did not report");
  }

  /** write-in-flight callbacks bracket every write call so the watchdog sees it */
  @Test
  public void writeBeginAndEndBracketGatheringWrite() throws IOException {
    FakeChannel channel = new FakeChannel();
    List<String> events = new ArrayList<>();
    GatheringByteChannel slice =
        ActivityTrackingChannel.of(channel, () -> events.add("stamp"), () -> events.add("begin"), () -> events.add("end"));
    ByteBuffer[] bufs = {ByteBuffer.allocate(3), ByteBuffer.allocate(4)};
    slice.write(bufs, 0, bufs.length);
    Assertions.assertEquals(events, List.of("begin", "stamp", "end"));
  }

  /** the marker must clear even when the socket write fails, or the watchdog fires on dead sockets */
  @Test
  public void writeEndRunsWhenTheDelegateThrows() {
    GatheringByteChannel failing = new GatheringByteChannel() {

      @Override
      public int write(ByteBuffer src) throws IOException {
        throw new IOException("broken pipe");
      }

      @Override
      public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        throw new IOException("broken pipe");
      }

      @Override
      public long write(ByteBuffer[] srcs) throws IOException {
        throw new IOException("broken pipe");
      }

      @Override
      public boolean isOpen() { return true; }

      @Override
      public void close() { /* no-op callback */ }

    };
    AtomicInteger ends = new AtomicInteger();
    GatheringByteChannel slice = ActivityTrackingChannel.of(failing, () -> {}, () -> {}, ends::incrementAndGet);
    Assertions.assertThrows(IOException.class, () -> slice.write(ByteBuffer.allocate(4)));
    Assertions.assertEquals(ends.get(), 1, "writeEnd must run in finally");
  }

}
