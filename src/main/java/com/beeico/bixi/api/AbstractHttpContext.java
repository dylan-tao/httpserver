package com.beeico.bixi.api;

import java.util.Map;

/** Request routing context. */
public abstract class AbstractHttpContext {

  /** Creates a context for subclassing. */
  protected AbstractHttpContext() { /* no-op */ }

  /**
   * Returns the context path this handler is registered under.
   * @return the context path
   */
  public abstract String getPath();

  /**
   * Returns the server that owns this context.
   * @return the owning server
   */
  public abstract AbstractHttpServer getServer();

  /**
   * Returns the handler currently serving this context.
   * @return the handler
   */
  public abstract HttpHandler getHandler();

  /**
   * Replaces the handler serving this context.
   * @param handler the new handler
   */
  public abstract void setHandler(HttpHandler handler);

  /**
   * Adds a filter to the chain invoked for every request in this context.
   * @param filter the filter to append
   */
  public abstract void addFilter(AbstractFilter filter);

  /**
   * Returns the mutable attribute map shared by this context.
   * @return a concurrent map of context-scoped attributes
   */
  public abstract Map<String, Object> getAttributes();

  /**
   * Returns the authenticator protecting this context.
   * @return the installed authenticator, or {@code null}
   */
  public abstract AbstractAuthenticator getAuthenticator();

  /**
   * Installs the authenticator protecting this context.
   * @param authenticator the authenticator, or {@code null} to disable authentication
   */
  public abstract void setAuthenticator(AbstractAuthenticator authenticator);

}
