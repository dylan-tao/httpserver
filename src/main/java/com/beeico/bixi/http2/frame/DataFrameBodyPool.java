package com.beeico.bixi.http2.frame;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Bounded pool for full-size DATA frame bodies.
 * the frame parser allocates one {@code byte[frameLength]} per received frame;
 * on upload-heavy connections those are almost always exactly the connection's
 * configured {@code http2.maxFrameSize} (senders emit full frames), which is
 * pure allocation churn: the body is copied out in {@code Http2Stream.DataIn.read}
 * and dropped. this pool reuses those arrays.
 * safety argument: a body array has exactly one owner at any time - the
 * reader thread (parser) until it is enqueued on the target stream, the
 * handler thread (DataIn) afterwards. the ONLY return point is the
 * {@code queue.poll()} after the last byte is consumed, where no reference
 * remains. every other path (PADDED bodies - which are copied to a shorter
 * array and never match a bucket - abandoned queues on close/reset, frames
 * for unknown streams) simply drops the array for the GC to collect: a pooled
 * array that is never returned is garbage, never corruption.
 * <p>one bucket per full-frame size, because the size is per-server state: a
 * single bucket sized from the process-wide default handed every other server a
 * pool it never hit, and a bucket holds arrays of exactly one length so a borrow
 * can always be used by the frame that asked for it. the pool is global, so idle
 * connections retain nothing, and the worst-case retention is
 * {@link #MAX_RETAINED_BYTES} per configured frame size in the process.
 */
public final class DataFrameBodyPool {

  /**
   * hard cap on one bucket's bytes: with the default 16KB frame size this is
   * 256 retained arrays. Deliberately not a registry key: this is the global
   * pool's own retention policy, not a per-server budget - the bucket's byte
   * size already follows the server's http2.maxFrameSize, and a pool shared
   * across servers has no single config to read this from. Like the 250ms
   * close drain (a note on connection.drainTimeout), it stays a fixed value.
   */
  private static final int MAX_RETAINED_BYTES = 4 * 1024 * 1024;

  /**
   * only full-size bodies are pooled: partial frames (the tail of a body)
   * would leave the bucket with mostly-unusable short arrays
   */
  private static final ConcurrentMap<Integer, ArrayBlockingQueue<byte[]>> BUCKETS = new ConcurrentHashMap<>();

  private DataFrameBodyPool() {}

  /**
   * @param length the body size of the frame being read
   * @param fullFrameSize the connection's max frame size, the only length worth
   *          pooling - it is what makes a pooled array usable by the next frame
   * @return a buffer for an incoming frame body: a pooled array when this is a
   *         poolable full-size frame, a fresh allocation otherwise
   */
  public static byte[] borrow(final int length, final int fullFrameSize) {
    if (length != fullFrameSize || fullFrameSize > MAX_RETAINED_BYTES) {
      return new byte[length];
    }
    // read first: a frame is borrowed per frame, and computeIfAbsent takes a bin
    // lock even for a key already present
    ArrayBlockingQueue<byte[]> bucket = BUCKETS.get(fullFrameSize);
    if (bucket == null) {
      bucket = BUCKETS.computeIfAbsent(fullFrameSize, DataFrameBodyPool::newBucket);
    }
    final byte[] pooled = bucket.poll();
    return pooled != null ? pooled : new byte[length];
  }

  /**
   * return a fully-consumed body to the bucket its length was borrowed from;
   * arrays of any other length (and a full bucket) are silently discarded for GC.
   * @return true when the array was retained in a bucket, false when it was dropped for GC
   */
  public static boolean release(final byte[] body) {
    final ArrayBlockingQueue<byte[]> bucket = BUCKETS.get(body.length);
    // a full bucket rejects the offer and the array is dropped for GC
    return bucket != null && bucket.offer(body);
  }

  /** a size above the byte cap gets no bucket at all, rather than one oversized array retained */
  private static ArrayBlockingQueue<byte[]> newBucket(final int fullFrameSize) {
    return new ArrayBlockingQueue<>(MAX_RETAINED_BYTES / fullFrameSize);
  }

}
