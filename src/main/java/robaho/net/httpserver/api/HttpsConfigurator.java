package robaho.net.httpserver.api;

import javax.net.ssl.SSLContext;
import java.util.Objects;

/** TLS configuration callback. */
public class HttpsConfigurator {

  private final SSLContext context;

  public HttpsConfigurator(SSLContext context) {
    this.context = Objects.requireNonNull(context, "null SSLContext");
  }

  public SSLContext getSSLContext() { return context; }

  public void configure(HttpsParameters parameters) {}

}
