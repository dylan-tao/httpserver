package robaho.net.httpserver.api;

import javax.net.ssl.SSLSession;

/** TLS-aware exchange. */
public abstract class HttpsExchange extends HttpExchange {

  public abstract SSLSession getSSLSession();

}
