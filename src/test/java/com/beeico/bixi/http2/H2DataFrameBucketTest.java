package com.beeico.bixi.http2;

import com.beeico.bixi.http2.frame.DataFrameBodyPool;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The DATA body pool buckets by frame size because the frame size is per-server state: a pool
 * sized from the process-wide default served whichever server matched that default and quietly
 * allocated fresh arrays for every other one, while a size above the retention cap retained one
 * oversized array and broke the bound its own javadoc stated.
 */
public class H2DataFrameBucketTest {

  /** a returned array comes back to the size that released it, and to no other */
  @Test
  public void aReleasedBodyReturnsToItsOwnBucket() {
    byte[] wide = DataFrameBodyPool.borrow(32768, 32768);
    Assertions.assertEquals(wide.length, 32768);
    DataFrameBodyPool.release(wide);
    Assertions.assertSame(DataFrameBodyPool.borrow(32768, 32768), wide,
        "a full frame of the size a bucket holds must be served from it");
    byte[] other = DataFrameBodyPool.borrow(16384, 16384);
    try {
      Assertions.assertNotSame(other, wide, "a 16KB bucket must not hand out a 32KB array");
    } finally {
      DataFrameBodyPool.release(other);
    }
  }

  /** a tail frame is not a full frame: pooling it would leave the bucket holding short arrays */
  @Test
  public void aPartialFrameIsNeverPooled() {
    byte[] tail = DataFrameBodyPool.borrow(1000, 16384);
    Assertions.assertEquals(tail.length, 1000);
    DataFrameBodyPool.release(tail);
    Assertions.assertNotSame(DataFrameBodyPool.borrow(1000, 16384), tail,
        "a borrowed partial must not be reused, which is what keeps every bucket one length deep");
  }

  /** the cap is a byte budget: a size that cannot fit even one array gets no bucket at all */
  @Test
  public void aBucketLargerThanTheRetentionCapIsNotCreated() {
    int oversized = 8 * 1024 * 1024;
    byte[] body = DataFrameBodyPool.borrow(oversized, oversized);
    Assertions.assertEquals(body.length, oversized);
    DataFrameBodyPool.release(body);
    Assertions.assertNotSame(DataFrameBodyPool.borrow(oversized, oversized), body,
        "retaining one 8MB array would exceed the documented 4MB per-bucket bound");
  }

}
