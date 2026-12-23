package com.beeico.bixi.http2.frame;

/**
 * Connection-level credit check needed by the frame parser before allocating a DATA payload.
 */
@FunctionalInterface
public interface DataCreditSource {

  boolean dataFrameFitsConnectionWindow(int length);

}
