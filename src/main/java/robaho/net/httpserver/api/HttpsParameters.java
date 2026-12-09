package robaho.net.httpserver.api;

import javax.net.ssl.SSLParameters;
import java.net.InetSocketAddress;

/** TLS configuration view passed to a {@link HttpsConfigurator}. */
public abstract class HttpsParameters {

  public abstract InetSocketAddress getClientAddress();

  public abstract HttpsConfigurator getHttpsConfigurator();

  public abstract void setSSLParameters(SSLParameters parameters);

  public abstract SSLParameters getSSLParameters();

}
