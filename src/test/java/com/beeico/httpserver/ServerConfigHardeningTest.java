package com.beeico.httpserver;

import java.util.Properties;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerConfig;

/**
 * Numeric configuration is read inside the static DEFAULT initializer, so an
 * unguarded parse turned one malformed -D property into ExceptionInInitializerError
 * for the whole JVM. A 0 maxReqTimeSeconds also survived as 0 rather than the -1
 * "unlimited" sentinel, and the cleaner (which only tests != -1) then closed
 * every busy connection on each sweep.
 */
public class ServerConfigHardeningTest {

  private static final String PREFIX = "com.beeico.httpserver.";

  private static ServerConfig config(String key, String value) {
    Properties props = new Properties();
    props.setProperty(PREFIX + key, value);
    return ServerConfig.from(props);
  }

  /** a non-numeric value falls back instead of poisoning the class initializer */
  @Test
  public void malformedNumberFallsBack() {
    Assert.assertEquals(config("maxConnectionCount", "ten").getMaxConnectionCount(),
        ServerConfig.from(new Properties()).getMaxConnectionCount(), "must fall back to the default");
    // the DEFAULT singleton is still usable, which is what an
    // ExceptionInInitializerError would have destroyed
    Assert.assertTrue(ServerConfig.http2MaxConcurrentStreamCount() >= -1);
  }

  /** an out-of-range int property clamps instead of wrapping into a negative limit */
  @Test
  public void outOfRangeIntClamps() {
    Assert.assertTrue(config("maxConnectionCount", "7000000000").getMaxConnectionCount() > 0,
        "must clamp instead of wrapping negative");
  }

  /** only -1 means unlimited: 0 must not become a zero-length request budget */
  @Test
  public void zeroMaxReqTimeMeansUnlimited() {
    Assert.assertEquals(config("maxReqTimeSeconds", "0").getMaxReqTimeMillis(), -1);
    Assert.assertEquals(config("maxReqTimeSeconds", "-1").getMaxReqTimeMillis(), -1);
    Assert.assertEquals(config("maxReqTimeSeconds", "5").getMaxReqTimeMillis(), 5000);
  }

}
