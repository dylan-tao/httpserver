package robaho.net.httpserver;

import robaho.net.httpserver.api.HttpsConfigurator;
import robaho.net.httpserver.api.HttpsParameters;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.net.InetSocketAddress;

class SSLConfigurator {

  static void configure(SSLSocket s, HttpsConfigurator cfg) {
    s.setUseClientMode(false);
    if (cfg == null)
      return;
    InetSocketAddress remoteAddress = (InetSocketAddress) s.getRemoteSocketAddress();
    Parameters params = new Parameters(cfg, remoteAddress);
    cfg.configure(params);
    SSLParameters sslParams = params.getSSLParameters();
    if (sslParams != null) {
      s.setSSLParameters(sslParams);
    }
  }

  static class Parameters extends HttpsParameters {

    InetSocketAddress addr;

    HttpsConfigurator cfg;

    Parameters(HttpsConfigurator cfg, InetSocketAddress addr) {
      this.addr = addr;
      this.cfg = cfg;
    }

    @Override
    public InetSocketAddress getClientAddress() { return addr; }

    @Override
    public HttpsConfigurator getHttpsConfigurator() { return cfg; }

    SSLParameters params;

    @Override
    public void setSSLParameters(SSLParameters p) { params = p; }

    @Override
    public SSLParameters getSSLParameters() { return params; }

  }

}
