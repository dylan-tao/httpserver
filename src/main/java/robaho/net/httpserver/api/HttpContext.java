package robaho.net.httpserver.api;

import java.util.Map;

/** Request routing context. */
public abstract class HttpContext {

  public abstract String getPath();

  public abstract HttpServer getServer();

  public abstract HttpHandler getHandler();

  public abstract void setHandler(HttpHandler handler);

  public abstract void addFilter(Filter filter);

  public abstract Map<String, Object> getAttributes();

  public abstract Authenticator getAuthenticator();

  public abstract Authenticator setAuthenticator(Authenticator authenticator);

}
