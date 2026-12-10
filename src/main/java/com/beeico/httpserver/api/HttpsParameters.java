package com.beeico.httpserver.api;

import java.net.InetSocketAddress;
import javax.net.ssl.SSLParameters;

/** TLS configuration view passed to a {@link HttpsConfigurator}. */
public abstract class HttpsParameters {

  public abstract InetSocketAddress getClientAddress();

  public abstract HttpsConfigurator getHttpsConfigurator();

  public abstract void setSSLParameters(SSLParameters parameters);

  public abstract SSLParameters getSSLParameters();

}
