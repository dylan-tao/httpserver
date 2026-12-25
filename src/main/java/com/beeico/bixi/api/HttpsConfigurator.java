package com.beeico.bixi.api;

import javax.net.ssl.SSLContext;
import java.util.Objects;

/** TLS configuration callback. */
public class HttpsConfigurator {

  /** context. */
  private final SSLContext context;

  /**
   * Creates a configurator backed by the given TLS context.
   * @param context the SSL context used for handshakes
   */
  public HttpsConfigurator(final SSLContext context) {
    this.context = Objects.requireNonNull(context, "null SSLContext");
  }

  /**
   * Returns the TLS context.
   * @return the configured SSL context
   */
  public SSLContext getSSLContext() { return context; }

  /**
   * Optional hook invoked before a TLS handshake; the default does nothing.
   * @param parameters handshake parameters that may be adjusted
   */
  public void configure(AbstractHttpsParameters parameters) { /* no-op callback */ }

}
