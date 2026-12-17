package com.beeico.httpserver.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.GatheringByteChannel;

/**
 * writev target for the h1 response path: delegates gathering writes to the
 * socket channel and stamps the connection's last-activity clock, so the
 * idle cleaner sees writev traffic exactly like buffered writes (Http2Stream
 * has its own activity plumbing and never goes through this class)
 */
public final class GatheringByteChannelSlice implements GatheringByteChannel {

  private final java.nio.channels.WritableByteChannel channel;

  private final Runnable activityStamp;

  private GatheringByteChannelSlice(java.nio.channels.WritableByteChannel channel, Runnable activityStamp) {
    this.channel = channel;
    this.activityStamp = activityStamp;
  }

  /** wrap a socket channel; activityStamp runs after every successful write */
  public static GatheringByteChannel of(java.nio.channels.WritableByteChannel channel, Runnable activityStamp) {
    return new GatheringByteChannelSlice(channel, activityStamp);
  }

  @Override
  public int write(ByteBuffer src) throws IOException {
    int n = channel.write(src);
    if (n > 0 && activityStamp != null) {
      activityStamp.run();
    }
    return n;
  }

  @Override
  public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
    // the only production caller passes a SocketChannel, which implements
    // GatheringByteChannel; the generic fallback was unreachable
    long n = ((GatheringByteChannel) channel).write(srcs, offset, length);
    if (n > 0 && activityStamp != null) {
      activityStamp.run();
    }
    return n;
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
