package com.beeico.bixi.api;

import javax.net.ssl.SSLSession;

/** TLS-aware exchange. */
public interface HttpsExchange extends HttpExchange {

  /**
   * Returns the TLS session of the connection.
   * @return the SSL session
   */
  SSLSession getSSLSession();

}
