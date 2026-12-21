package com.beeico.bixi.api;

import javax.net.ssl.SSLSession;

/** TLS-aware exchange. */
public interface HttpsExchange extends HttpExchange {

  SSLSession getSSLSession();

}
