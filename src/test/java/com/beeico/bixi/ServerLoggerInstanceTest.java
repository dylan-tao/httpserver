package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

/**
 * Multiple servers in one JVM must be distinguishable in the framework log
 * without registering a per-instance logger name in the JUL LogManager (which
 * would retain logger objects for the process lifetime).
 */
public class ServerLoggerInstanceTest {

  private static final class CapturingHandler extends Handler {

    final List<String> messages = new CopyOnWriteArrayList<>();

    @Override
    public void publish(LogRecord logRecord) {
      messages.add(logRecord.getMessage());
    }

    @Override
    public void flush() { /* no-op callback */ }

    @Override
    public void close() { /* no-op callback */ }

  }

  @Test
  public void logLinesCarryDistinctServerInstancePrefix() throws Exception {
    java.util.logging.Logger julRoot = java.util.logging.Logger.getLogger("com.beeico.bixi");
    java.util.logging.Level previous = julRoot.getLevel();
    CapturingHandler handler = new CapturingHandler();
    julRoot.addHandler(handler);
    julRoot.setLevel(java.util.logging.Level.ALL);
    try {
      AbstractHttpServer first = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      AbstractHttpServer second = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      try {
        String firstPort = String.valueOf(first.getAddress().getPort());
        String secondPort = String.valueOf(second.getAddress().getPort());
        ((ServerFacadeImpl) first).server.logger().log(Level.INFO, "logger-probe-first");
        ((ServerFacadeImpl) second).server.logger().log(Level.INFO, "logger-probe-second");
        String firstLine = find(handler.messages, "logger-probe-first");
        String secondLine = find(handler.messages, "logger-probe-second");
        Assertions.assertNotNull(firstLine, "first probe was not logged: " + handler.messages);
        Assertions.assertNotNull(secondLine, "second probe was not logged: " + handler.messages);
        Assertions.assertTrue(firstLine.contains(firstPort), "log line must identify its server: " + firstLine);
        Assertions.assertTrue(secondLine.contains(secondPort), "log line must identify its server: " + secondLine);
        Assertions.assertNotEquals(firstLine.substring(0, firstLine.indexOf("logger-probe")),
            secondLine.substring(0, secondLine.indexOf("logger-probe")),
            "two server instances must not share an identical log prefix");
      } finally {
        first.stop(0);
        second.stop(0);
      }
    } finally {
      julRoot.removeHandler(handler);
      julRoot.setLevel(previous);
    }
  }

  private static String find(List<String> messages, String needle) {
    for (String message : messages) {
      if (message != null && message.contains(needle)) {
        return message;
      }
    }
    return null;
  }

}
