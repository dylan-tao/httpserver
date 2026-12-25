package com.beeico.bixi.websockets;

import com.beeico.bixi.api.HttpExchange;

import java.io.IOException;

public class EchoWebSocketHandler extends AbstractWebSocketHandler {

  @Override
  protected AbstractWebSocket openWebSocket(HttpExchange exchange) {
    return new EchoWebSocket(exchange);
  }

  private static class EchoWebSocket extends AbstractWebSocket {

    public EchoWebSocket(HttpExchange exchange) {
      super(exchange);
    }

    @Override
    protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

    private StringBuilder sb = new StringBuilder();

    @Override
    protected void onMessage(WebSocketFrame message) throws WebSocketException {
      sb.append(message.getTextPayload());
      if (message.isFin()) {
        String msg = sb.toString();
        sb = new StringBuilder();
        try {
          super.send(msg);
        } catch (IOException e) {
          throw new WebSocketException(e);
        }
      }
    }

    @Override
    protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

  }

}
