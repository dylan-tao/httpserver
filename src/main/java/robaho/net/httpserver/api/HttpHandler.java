package robaho.net.httpserver.api;

import java.io.IOException;

@FunctionalInterface
public interface HttpHandler {

  void handle(HttpExchange exchange) throws IOException;

}
