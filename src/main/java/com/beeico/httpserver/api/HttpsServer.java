package com.beeico.httpserver.api;

/** HTTPS server entry point. */
public abstract class HttpsServer extends HttpServer {

  public abstract void setHttpsConfigurator(HttpsConfigurator configurator);

  public abstract HttpsConfigurator getHttpsConfigurator();

}
