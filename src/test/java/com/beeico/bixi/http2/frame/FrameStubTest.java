package com.beeico.bixi.http2.frame;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

/**
 * Parse-only frames must never silently serialize a header without its body:
 * the outbound path constructs frames directly at the send site, so a
 * parse-only stub's writeTo must fail loudly instead of emitting a truncated
 * frame.
 */
public class FrameStubTest {

  private static FrameHeader header(int length, FrameType type, int streamId) {
    return new FrameHeader(length, type, FrameFlag.NONE, streamId);
  }

  @Test
  public void pushPromiseStubRefusesSerialization() {
    PushPromiseFrame frame = new PushPromiseFrame(header(4, FrameType.PUSH_PROMISE, 1));
    Assertions.assertThrows(UnsupportedOperationException.class, () -> frame.writeTo(new ByteArrayOutputStream()));
  }

  @Test
  public void continuationStubRefusesSerialization() {
    ContinuationFrame frame = new ContinuationFrame(header(3, FrameType.CONTINUATION, 1), new byte[3]);
    Assertions.assertThrows(UnsupportedOperationException.class, () -> frame.writeTo(new ByteArrayOutputStream()));
  }

  @Test
  public void priorityStubRefusesSerialization() {
    PriorityFrame frame = new PriorityFrame(header(5, FrameType.PRIORITY, 1));
    Assertions.assertThrows(UnsupportedOperationException.class, () -> frame.writeTo(new ByteArrayOutputStream()));
  }

  @Test
  public void unknownStubRefusesSerialization() {
    UnknownFrame frame = new UnknownFrame(header(4, FrameType.UNKNOWN, 0), new byte[4]);
    Assertions.assertThrows(UnsupportedOperationException.class, () -> frame.writeTo(new ByteArrayOutputStream()));
  }

  @Test
  public void outboundPingStillWritesFullFrame() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    new PingFrame().writeTo(out);
    Assertions.assertEquals(out.size(), 9 + 8, "PING frame must keep its 8-byte payload on the wire");
  }

}
