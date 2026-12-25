package com.beeico.bixi.api;

/** HTTPS server entry point. */
public abstract class AbstractHttpsServer extends AbstractHttpServer {

  /** Creates an HTTPS server for subclassing. */
  protected AbstractHttpsServer() {
    super();
  }

  /**
   * Installs the configurator used for TLS handshakes.
   * @param configurator the new configurator
   */
  public abstract void setHttpsConfigurator(HttpsConfigurator configurator);

  /**
   * Returns the installed configurator.
   * @return the current configurator
   */
  public abstract HttpsConfigurator getHttpsConfigurator();

}
