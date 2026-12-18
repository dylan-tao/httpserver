package com.beeico.httpserver;

import java.util.List;
import java.util.Properties;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerConfig;

/**
 * A value that cannot be honoured used to be silently repaired: a ceiling of 0 read as
 * "unlimited", an out-of-range long wrapped into a negative limit, a boolean spelled "yes"
 * folded into its default. Parsing still never throws - an uncaught parse inside the static
 * DEFAULT initializer became ExceptionInInitializerError and bricked the library for the
 * whole JVM - but the refusal is recorded, and the single startup call to validate() names
 * every bad key at once.
 */
public class ServerConfigHardeningTest {

  private static final String PREFIX = "com.beeico.httpserver.";

  private static ServerConfig config(String key, String value) {
    Properties props = new Properties();
    props.setProperty(PREFIX + key, value);
    return ServerConfig.from(props);
  }

  /** a non-numeric value keeps the warn-and-fall-back path: it is not a value to honour */
  @Test
  public void malformedNumberFallsBack() {
    ServerConfig parsed = config("maxConnectionCount", "ten");
    Assert.assertEquals(parsed.getMaxConnectionCount(), ServerConfig.from(new Properties()).getMaxConnectionCount(),
        "must fall back to the default");
    Assert.assertTrue(parsed.violations().isEmpty(), "a malformed number must not be a startup failure");
    // the DEFAULT singleton is still usable, which is what an
    // ExceptionInInitializerError would have destroyed
    Assert.assertTrue(ServerConfig.http2MaxConcurrentStreamCount() >= -1);
  }

  /** an out-of-range int property is named, and held at the edge instead of wrapping */
  @Test
  public void outOfRangeIntIsNamedNotWrapped() {
    ServerConfig parsed = config("maxConnectionCount", "7000000000");
    Assert.assertTrue(parsed.getMaxConnectionCount() > 0, "must clamp instead of wrapping negative");
    Assert.assertEquals(parsed.violations().size(), 1, "must refuse to silently repair: " + parsed.violations());
    Assert.expectThrows(IllegalStateException.class, parsed::validate);
  }

  /** 0 is not a spelling of unlimited, so it fails startup instead of meaning "no ceiling" */
  @Test
  public void zeroCeilingFailsStartup() {
    ServerConfig parsed = config("maxReqTimeSeconds", "0");
    Assert.assertEquals(parsed.violations().size(), 1);
    String message = Assert.expectThrows(IllegalStateException.class, parsed::validate).getMessage();
    Assert.assertTrue(message.contains("maxReqTimeSeconds"), message);
    Assert.assertEquals(config("maxReqTimeSeconds", "-1").getMaxReqTimeMillis(), ServerConfig.UNLIMITED);
    Assert.assertEquals(config("maxReqTimeSeconds", "5").getMaxReqTimeMillis(), 5000);
  }

  /** every ceiling key treats 0 the same way, including the one whose default is a real cap */
  @Test
  public void zeroIsProtectedAcrossCeilingKeys() {
    for (String key : new String[] {"maxConnectionCount", "maxIdleConnectionCount", "maxReqHeaderBlockBytes",
        "maxRequestBodyBytes", "maxFormParamCount", "maxFormBytes", "maxMultipartFieldBytes", "maxBufferedWebSocketBytes",
        "http2MaxConcurrentStreamCount"}) {
      ServerConfig parsed = config(key, "0");
      Assert.assertEquals(parsed.violations().size(), 1, key + "=0 must be refused");
      Assert.expectThrows(IllegalStateException.class, parsed::validate);
    }
  }

  /** -1 is the only negative spelling, and it means unlimited everywhere it is legal */
  @Test
  public void minusOneIsTheOnlyNegativeSpelling() {
    ServerConfig parsed = config("maxRequestBodyBytes", "-2");
    Assert.assertEquals(parsed.violations().size(), 1);
    Assert.expectThrows(IllegalStateException.class, parsed::validate);
    Assert.assertEquals(config("maxRequestBodyBytes", "-1").getMaxRequestBodyBytes(), ServerConfig.UNLIMITED);
    Assert.assertEquals(config("maxBufferedWebSocketBytes", "-1").getMaxBufferedWebSocketBytes(), ServerConfig.UNLIMITED);
  }

  /** an enable switch is a boolean: 0, -1 and "yes" are all refusals, not spellings of false */
  @Test
  public void enableSwitchesMustBeBoolean() {
    for (String key : new String[] {"idleReclaimEnabled", "idleReclaimGcEnabled", "http2AutoTuneEnabled",
        "http2KeepAlivePingEnabled", "poolRequestHeaders", "virtualThreads"}) {
      for (String value : new String[] {"yes", "1", "0", "-1", "on"}) {
        ServerConfig parsed = config(key, value);
        Assert.assertEquals(parsed.violations().size(), 1, key + "=" + value + " must be refused");
        Assert.assertTrue(parsed.violations().get(0).contains("must be true or false"), parsed.violations().toString());
      }
      Assert.assertTrue(config(key, "TRUE").violations().isEmpty(), key + " must accept true in any case");
      Assert.assertTrue(config(key, "false").violations().isEmpty(), key + " must accept false");
    }
  }

  /** a hard range is enforced, not clamped: the operator hears about it before the traffic does */
  @Test
  public void protocolRangesFailStartup() {
    Assert.assertEquals(config("http2MaxFrameBytes", "100").violations().size(), 1, "below the RFC 9113 minimum");
    Assert.assertEquals(config("http2MaxFrameBytes", "16777216").violations().size(), 1, "above the RFC 9113 maximum");
    Assert.assertEquals(config("bufferBytes", "16").violations().size(), 1, "below the allocation floor");
    Assert.assertEquals(config("http2ConnectionWindowBytes", "1024").violations().size(), 1, "below the RFC 9113 default");
    Assert.assertEquals(config("http2MaxFrameBytes", "16384").violations(), List.of(), "the floor itself is legal");
  }

  /** one error naming every mistake, so a stale deployment is fixed in one restart */
  @Test
  public void allViolationsReportTogether() {
    Properties props = new Properties();
    props.setProperty(PREFIX + "maxRequestBodyBytes", "0");
    props.setProperty(PREFIX + "http2MaxFrameBytes", "1");
    props.setProperty(PREFIX + "idleReclaimEnabled", "maybe");
    String message = Assert.expectThrows(IllegalStateException.class, () -> ServerConfig.from(props).validate()).getMessage();
    Assert.assertTrue(message.contains("maxRequestBodyBytes"), message);
    Assert.assertTrue(message.contains("http2MaxFrameBytes"), message);
    Assert.assertTrue(message.contains("idleReclaimEnabled"), message);
  }

  /** building the server is what fails, not reading the config */
  @Test
  public void serverBuildRejectsARefusedValue() throws Exception {
    IllegalStateException failure = Assert.expectThrows(IllegalStateException.class,
        () -> ServerBuilder.http().port(0).config(config("maxBufferedWebSocketBytes", "0"))
            .context("/", exchange -> exchange.sendResponseHeaders(204, -1)).build().start());
    Assert.assertTrue(failure.getMessage().contains("maxBufferedWebSocketBytes"), failure.getMessage());
  }

}
