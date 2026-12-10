/**
 * Non-exported implementation package. The supported public API lives in
 * {@link com.beeico.httpserver.api}; applications configure and start servers
 * through {@link com.beeico.httpserver.api.ServerBuilder}.
 * <p>Everything here (and everything in {@code com.beeico.httpserver.internal})
 * is implementation detail: classes may be package-private, or public only for
 * intra-module wiring, and carry no compatibility promise across releases.
 */
package com.beeico.httpserver;
