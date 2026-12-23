package com.beeico.bixi.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;

/**
 * writev target for the h1 response path: delegates gathering writes to the
 * socket channel and stamps the connection's last-activity clock, so the
 * idle cleaner sees writev traffic exactly like buffered writes (Http2Stream
 * has its own activity plumbing and never goes through this class)
 */
public final class ActivityTrackingChannel implements GatheringByteChannel {

  private final java.nio.channels.WritableByteChannel channel;

  private final Runnable activityStamp;

  private final Runnable writeBegin;

  private final Runnable writeEnd;

  private ActivityTrackingChannel(java.nio.channels.WritableByteChannel channel, Runnable activityStamp, Runnable writeBegin,
      Runnable writeEnd) {
    this.channel = channel;
    this.activityStamp = activityStamp;
    this.writeBegin = writeBegin;
    this.writeEnd = writeEnd;
  }

  /** wrap a socket channel; activityStamp runs after every successful write */
  public static GatheringByteChannel of(java.nio.channels.WritableByteChannel channel, Runnable activityStamp) {
    return new ActivityTrackingChannel(channel, activityStamp, null, null);
  }

  /**
   * wrap a socket channel with write-in-flight callbacks: writeBegin runs
   * before the channel write blocks and writeEnd in a finally afterwards, so
   * a stalled gathering write is visible to the connection's write-timeout
   * watchdog just like a stalled buffered write
   */
  public static GatheringByteChannel of(java.nio.channels.WritableByteChannel channel, Runnable activityStamp,
      Runnable writeBegin, Runnable writeEnd) {
    return new ActivityTrackingChannel(channel, activityStamp, writeBegin, writeEnd);
  }

  @Override
  public int write(ByteBuffer src) throws IOException {
    if (writeBegin != null) {
      writeBegin.run();
    }
    try {
      int n = channel.write(src);
      if (n > 0 && activityStamp != null) {
        activityStamp.run();
      }
      return n;
    } finally {
      if (writeEnd != null) {
        writeEnd.run();
      }
    }
  }

  @Override
  public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
    if (writeBegin != null) {
      writeBegin.run();
    }
    try {
      // the only production caller passes a SocketChannel, which implements
      // GatheringByteChannel; the generic fallback was unreachable
      long n = ((GatheringByteChannel) channel).write(srcs, offset, length);
      if (n > 0 && activityStamp != null) {
        activityStamp.run();
      }
      return n;
    } finally {
      if (writeEnd != null) {
        writeEnd.run();
      }
    }
  }

  @Override
  public long write(ByteBuffer[] srcs) throws IOException {
    return write(srcs, 0, srcs.length);
  }

  @Override
  public boolean isOpen() { return channel.isOpen(); }

  @Override
  public void close() throws IOException {
    // NOT the resource owner: the owned streams close the socket. closing
    // here would race the exchange lifecycle
  }

}
