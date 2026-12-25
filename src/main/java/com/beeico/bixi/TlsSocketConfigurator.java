package com.beeico.bixi;

import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.AbstractHttpsParameters;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.net.InetSocketAddress;

/** TlsSocketConfigurator. */
final class TlsSocketConfigurator {

  private TlsSocketConfigurator() { /* static helpers only */ }

  static void configure(final SSLSocket s, final HttpsConfigurator cfg) {
    s.setUseClientMode(false);
    if (cfg == null) {
      return;
    }
    final InetSocketAddress remoteAddress = (InetSocketAddress) s.getRemoteSocketAddress();
    final Parameters params = new Parameters(cfg, remoteAddress);
    cfg.configure(params);
    final SSLParameters sslParams = params.getSSLParameters();
    if (sslParams != null) {
      s.setSSLParameters(sslParams);
    }
  }

  /** Parameters. */
  static class Parameters extends AbstractHttpsParameters {

    /** addr. */
    InetSocketAddress addr;

    /** cfg. */
    HttpsConfigurator cfg;

    /** params. */
    SSLParameters params;

    Parameters(final HttpsConfigurator cfg, final InetSocketAddress addr) {
      super();
      this.addr = addr;
      this.cfg = cfg;
    }

    @Override
    public InetSocketAddress getClientAddress() { return addr; }

    @Override
    public HttpsConfigurator getHttpsConfigurator() { return cfg; }

    @Override
    public void setSSLParameters(final SSLParameters p) { params = p; }

    @Override
    public SSLParameters getSSLParameters() { return params; }

  }

}
