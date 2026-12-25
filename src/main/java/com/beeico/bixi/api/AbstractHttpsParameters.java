package com.beeico.bixi.api;

import javax.net.ssl.SSLParameters;
import java.net.InetSocketAddress;

/** TLS configuration view passed to a {@link HttpsConfigurator}. */
public abstract class AbstractHttpsParameters {

  /** Creates handshake parameters for subclassing. */
  protected AbstractHttpsParameters() { /* no-op */ }

  /**
   * Returns the address of the connecting client.
   * @return the remote client address
   */
  public abstract InetSocketAddress getClientAddress();

  /**
   * Returns the configurator that received these parameters.
   * @return the owning configurator
   */
  public abstract HttpsConfigurator getHttpsConfigurator();

  /**
   * Overrides the TLS parameters used for the handshake.
   * @param parameters the replacement SSL parameters
   */
  public abstract void setSSLParameters(SSLParameters parameters);

  /**
   * Returns the TLS parameters used for the handshake.
   * @return the current SSL parameters
   */
  public abstract SSLParameters getSSLParameters();

}
