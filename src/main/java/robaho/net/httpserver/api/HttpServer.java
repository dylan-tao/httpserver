package robaho.net.httpserver.api;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.Executor;

/** HTTP server entry point. */
public abstract class HttpServer implements ServerRuntime {

  public abstract void bind(InetSocketAddress address, int backlog) throws IOException;

  @Override
  public abstract void start();

  public abstract void setExecutor(Executor executor);

  public abstract Executor getExecutor();

  public abstract void stop(int delay);

  @Override
  public abstract void stop();

  @Override
  public abstract void stop(Duration delay);

  @Override
  public abstract boolean isRunning();

  @Override
  public abstract void awaitTermination() throws InterruptedException;

  public abstract HttpContext createContext(String path, HttpHandler handler);

  public abstract HttpContext createContext(String path);

  public abstract void removeContext(String path) throws IllegalArgumentException;

  public abstract void removeContext(HttpContext context) throws IllegalArgumentException;

  public abstract InetSocketAddress getAddress();

  @Override
  public InetSocketAddress address() {
    return getAddress();
  }

  @Override
  public void close() {
    stop();
  }

}
