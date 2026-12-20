package com.beeico.httpserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ConfigKey;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerConfig;

/**
 * What a key accepts is decided by its suffix, and a value that does not fit is a startup failure
 * rather than a repair: {@code connection.bufferSize=16} used to mean 16 bytes, {@code 0} used to
 * mean "no ceiling", and a key nobody recognized used to mean "use the default". Parsing still
 * never throws - an uncaught exception inside the static DEFAULT initializer became
 * {@code ExceptionInInitializerError} and bricked the library for the whole JVM - but every refusal
 * is recorded, and one call to {@link ServerConfig#validate()} names all of them with the full
 * dotted key, the units it accepts, its range, its default and what it is for.
 */
public class ServerConfigHardeningTest {

  private static final String PREFIX = "com.beeico.httpserver.";

  private static ServerConfig config(String key, String value) {
    Properties props = new Properties();
    props.setProperty(PREFIX + key, value);
    return ServerConfig.from(props);
  }

  /**
   * a key written on its own, with the switches it sits behind already turned on. without that, a
   * gated key would be refused for being dead config and the test would be measuring the gate rather
   * than the value
   */
  private static ServerConfig live(String key, String value) {
    Properties props = new Properties();
    props.setProperty(PREFIX + key, value);
    openGates(props, byPath(key));
    return ServerConfig.from(props);
  }

  private static void openGates(Properties props, ConfigKey key) {
    if (key.gatePath == null) {
      return;
    }
    ConfigKey gate = byPath(key.gatePath);
    openGates(props, gate);
    if (!props.containsKey(gate.fullName())) {
      props.setProperty(gate.fullName(), key.gateOnValue());
    }
  }

  private static ConfigKey byPath(String path) {
    for (ConfigKey candidate : ConfigKey.values()) {
      if (candidate.path.equals(path)) {
        return candidate;
      }
    }
    throw new IllegalArgumentException(path);
  }

  /** the number a key resolves to, after its unit has been applied */
  private static long value(String key, String written) {
    Assert.assertEquals(live(key, written).violations(), List.of(), key + "=" + written + " should have been accepted");
    return byPath(key).read(liveProps(key, written), List.of());
  }

  private static Properties liveProps(String key, String written) {
    Properties props = new Properties();
    props.setProperty(PREFIX + key, written);
    openGates(props, byPath(key));
    return props;
  }

  /** a value with no unit is not a value: it is a question the configuration never answers */
  @Test
  public void aMagnitudeWithoutAUnitIsRefused() {
    for (String[] pair : new String[][] {{"connection.bufferSize", "16384"}, {"request.timeout", "30"},
        {"http2.pingInterval", "5000"}, {"idleReclaim.minReturnSize", "64"}, {"form.maxSize", "10485760"}}) {
      ServerConfig parsed = live(pair[0], pair[1]);
      Assert.assertEquals(parsed.violations().size(), 1, pair[0] + "=" + pair[1] + " carries no unit");
      Assert.assertTrue(parsed.violations().get(0).contains("carries no unit"), parsed.violations().get(0));
      Assert.assertTrue(parsed.violations().get(0).contains(PREFIX + pair[0]), "the message must name the full key");
      Assert.expectThrows(IllegalStateException.class, parsed::validate);
    }
  }

  /** a count is the one kind written bare, and it refuses a unit for the same reason */
  @Test
  public void aCountIsBareAndRefusesAUnit() {
    Assert.assertEquals(value("connection.maxCount", "500"), 500);
    Assert.assertEquals(value("request.maxHeaderCount", "200"), 200);
    ServerConfig parsed = config("connection.maxCount", "500kb");
    Assert.assertEquals(parsed.violations().size(), 1, "a count has no unit to interpret: " + parsed.violations());
    Assert.assertTrue(parsed.violations().get(0).contains("a count carries no unit"), parsed.violations().get(0));
  }

  /** the suffix picks the family, so a size written as a time is called out as that mistake */
  @Test
  public void unitsAreReadInTheFamilyTheSuffixPromises() {
    Assert.assertEquals(value("connection.bufferSize", "16kb"), 16384);
    Assert.assertEquals(value("connection.bufferSize", "1mb"), 1048576);
    Assert.assertEquals(value("request.timeout", "2m"), 120000);
    Assert.assertEquals(value("request.timeout", "500ms"), 500);
    Assert.assertEquals(value("idleReclaim.quietDuration", "5m"), 300000);
    Assert.assertEquals(value("form.maxSize", "10mb"), 10485760);

    ServerConfig sizeWithTime = config("connection.bufferSize", "16s");
    Assert.assertEquals(sizeWithTime.violations().size(), 1);
    Assert.assertTrue(sizeWithTime.violations().get(0).contains("carries a time unit"), sizeWithTime.violations().get(0));
    ServerConfig timeWithSize = config("request.timeout", "16mb");
    Assert.assertEquals(timeWithSize.violations().size(), 1);
    Assert.assertTrue(timeWithSize.violations().get(0).contains("carries a size unit"), timeWithSize.violations().get(0));
  }

  /** every default in the table is written in the grammar its own key enforces */
  @Test
  public void defaultsRoundTripThroughTheirOwnGrammar() {
    for (ConfigKey key : ConfigKey.values()) {
      ServerConfig parsed = live(key.path, key.defaultValue);
      Assert.assertEquals(parsed.violations(), List.of(), key.fullName() + "=" + key.defaultValue + " is its own default");
    }
  }

  /** 0 is not a spelling of unlimited, so it fails startup instead of meaning "no ceiling" */
  @Test
  public void zeroCeilingFailsStartup() {
    ServerConfig parsed = config("request.timeout", "0");
    Assert.assertEquals(parsed.violations().size(), 1);
    String message = Assert.expectThrows(IllegalStateException.class, parsed::validate).getMessage();
    Assert.assertTrue(message.contains("request.timeout"), message);
    Assert.assertEquals(config("request.timeout", "-1").getRequestTimeout(), ServerConfig.UNLIMITED);
    Assert.assertEquals(config("request.timeout", "5s").getRequestTimeout(), 5000);
  }

  /** every ceiling key treats 0 the same way, whether it spells off with -1 or with a switch */
  @Test
  public void zeroIsProtectedAcrossCeilingKeys() {
    for (String key : new String[] {"connection.maxCount", "connection.maxIdleCount", "request.maxHeaderBlockSize",
        "request.maxBodySize", "request.maxLineSize", "request.maxHeaderCount", "form.maxParamCount", "form.maxSize",
        "form.maxMultipartFieldSize", "webSocket.maxBufferedSize", "webSocket.maxFrameSize", "http2.maxConcurrentStreamCount",
        "ssl.handshakeTimeout"}) {
      ServerConfig parsed = config(key, "0");
      Assert.assertEquals(parsed.violations().size(), 1, key + "=0 must be refused: " + parsed.violations());
      Assert.expectThrows(IllegalStateException.class, parsed::validate);
    }
  }

  /** the keys whose value legitimately reaches zero, which is why they are a different role */
  @Test
  public void zeroIsHonouredWhereItMeansSomething() {
    Assert.assertEquals(value("connection.drainSize", "0b"), 0);
    Assert.assertEquals(value("http2.initialWindowSize", "0b"), 0);
    Assert.assertEquals(value("http2.headerTableSize", "0b"), 0);
    Assert.assertEquals(value("idleReclaim.minReturnSize", "0b"), 0);
  }

  /** -1 is the only negative spelling, and it means unlimited only where a ceiling is meaningful */
  @Test
  public void minusOneIsTheOnlyNegativeSpelling() {
    Assert.assertEquals(config("request.maxBodySize", "-2").violations().size(), 1);
    Assert.expectThrows(IllegalStateException.class, config("request.maxBodySize", "-2")::validate);
    Assert.assertEquals(config("request.maxBodySize", "-1").getRequestMaxBodySize(), ServerConfig.UNLIMITED);
    Assert.assertEquals(config("webSocket.maxBufferedSize", "-1").getWebSocketMaxBufferedSize(), ServerConfig.UNLIMITED);
    // a rate or a size that is consumed as a working budget has no "unlimited" to mean
    for (String key : new String[] {"connection.bufferSize", "connection.idleDuration", "http2.pingInterval",
        "request.maxLineSize", "idleReclaim.quietDuration"}) {
      ServerConfig parsed = live(key, "-1");
      Assert.assertEquals(parsed.violations().size(), 1, key + "=-1 must be refused");
      Assert.assertTrue(parsed.violations().get(0).contains("-1 is a ceiling, and this key is not one"),
          parsed.violations().get(0));
    }
  }

  /** an enable switch is a boolean: 0, -1 and "yes" are all refusals, not spellings of false */
  @Test
  public void enableSwitchesMustBeBoolean() {
    for (String key : new String[] {"idleReclaim.enabled", "idleReclaim.gcEnabled", "http2.autoTuneEnabled",
        "http2.pingEnabled", "connection.headerPoolingEnabled", "dispatch.virtualThreadEnabled",
        "http2.preRenderedInlineEnabled"}) {
      for (String value : new String[] {"yes", "1", "0", "-1", "on"}) {
        ServerConfig parsed = config(key, value);
        Assert.assertEquals(parsed.violations().size(), 1, key + "=" + value + " must be refused");
        Assert.assertTrue(parsed.violations().get(0).contains("true or false"), parsed.violations().toString());
      }
      Assert.assertTrue(config(key, "TRUE").violations().isEmpty(), key + " must accept true in any case");
      Assert.assertTrue(config(key, "false").violations().isEmpty(), key + " must accept false");
    }
  }

  /**
   * the promise every converted constant made on its way into the table: the row's default, read in
   * the base unit the kind promises, is the number that used to sit in the code. an operator who
   * configures nothing must not be able to tell the difference.
   */
  @Test
  public void aConvertedDefaultIsTheNumberItReplaced() {
    Assert.assertEquals(ConfigKey.CONNECTION_BUFFER_SIZE.defaultBase, 16_384);
    Assert.assertEquals(ConfigKey.CONNECTION_DRAIN_TIMEOUT.defaultBase, 1_000);
    Assert.assertEquals(ConfigKey.WEBSOCKET_CLOSE_HANDSHAKE_TIMEOUT.defaultBase, 10_000);
    Assert.assertEquals(ConfigKey.PROXY_CONNECT_TIMEOUT.defaultBase, 30_000);
    Assert.assertEquals(ConfigKey.PROXY_UPSTREAM_RESPONSE_TIMEOUT.defaultBase, 60_000);
    Assert.assertEquals(ConfigKey.PROXY_TUNNEL_SILENCE_DURATION.defaultBase, 30_000);
    Assert.assertEquals(ConfigKey.PROXY_MAX_IDLE_PER_HOST_COUNT.defaultBase, 8);
    Assert.assertEquals(ConfigKey.PROXY_MAX_IDLE_HOST_COUNT.defaultBase, 64);
    Assert.assertEquals(ConfigKey.PROXY_IDLE_RETENTION_DURATION.defaultBase, 30_000);
    Assert.assertEquals(ConfigKey.PROXY_MAX_HEADER_BLOCK_SIZE.defaultBase, 256 * 1024);
    // renamed rows keep their value, only the spelling and the kind moved
    Assert.assertEquals(ConfigKey.CONNECTION_IDLE_DURATION.defaultBase, 30_000);
    Assert.assertTrue(ConfigKey.DISPATCH_VIRTUAL_THREAD_ENABLED.readBoolean(new Properties(), new ArrayList<>()));
  }

  /** a hard range is enforced, not clamped: the operator hears about it before the traffic does */
  @Test
  public void protocolRangesFailStartup() {
    Assert.assertEquals(config("http2.maxFrameSize", "100b").violations().size(), 1, "below the RFC 9113 minimum");
    Assert.assertEquals(config("http2.maxFrameSize", "16777216b").violations().size(), 1, "above the RFC 9113 maximum");
    Assert.assertEquals(config("connection.bufferSize", "16b").violations().size(), 1, "below the allocation floor");
    Assert.assertEquals(config("http2.connectionWindowSize", "1024b").violations().size(), 1, "below the RFC 9113 default");
    Assert.assertEquals(config("http2.maxFrameSize", "16kb").violations(), List.of(), "the floor itself is legal");
    Assert.assertEquals(config("connection.bufferSize", "16kb").violations(), List.of(), "the default is legal");
  }

  /** a name that no key answers to is a failure, and it says what it probably meant */
  @Test
  public void anUnreadKeyFailsInsteadOfDefaulting() {
    ServerConfig typo = config("connection.maxConnectonCount", "100");
    Assert.assertEquals(typo.violations().size(), 1, typo.violations().toString());
    Assert.assertTrue(typo.violations().get(0).contains("matches no setting"), typo.violations().get(0));
    Assert.assertTrue(typo.violations().get(0).contains("connection.maxCount"),
        "a typo gets a suggestion: " + typo.violations().get(0));

    // this branch keeps no rename map, so every spelling that shipped in an older build is refused
    // the way a typo is - and the refusal has to send the operator to the dictionary, because it can
    // no longer name the key they meant
    for (String stale : new String[] {"bufferSize", "bufferBytes", "drainAmount", "http2Nodelay", "maxWebSocketFrameBytes",
        "idleIntervalSeconds", "websocketAllowedOrigins", "maxFormBytes", "http2OverSSL",
        // retired by this round: the bare leaf gained its domain, and the idle bound is a duration
        "virtualThreadEnabled", "connection.idleInterval"}) {
      ServerConfig unmapped = config(stale, "65536");
      Assert.assertEquals(unmapped.violations().size(), 1, stale + ": " + unmapped.violations());
      Assert.assertTrue(unmapped.violations().get(0).contains("matches no setting"), unmapped.violations().get(0));
      Assert.assertTrue(unmapped.violations().get(0).contains("ServerConfig.describe()"),
          stale + " is refused with a pointer to the key list: " + unmapped.violations().get(0));
      Assert.assertTrue(Assert.expectThrows(IllegalStateException.class, unmapped::validate).getMessage().contains(stale),
          stale + " must be named in the startup failure");
    }
  }

  /**
   * writing a key with nothing after the equals sign is configuring it, not leaving it alone: every
   * kind refuses it, so the operator learns the value never landed instead of running on a default
   * nobody asked for
   */
  @Test
  public void anEmptyValueIsRefusedRatherThanTreatedAsUnset() {
    for (String key : new String[] {"request.maxBodySize", "connection.idleDuration", "http2.maxFrameSize",
        "connection.maxCount", "webSocket.originPolicy", "connection.tcpNoDelayEnabled", "webSocket.allowedOrigins"}) {
      ServerConfig written = config(key, "");
      Assert.assertEquals(written.violations().size(), 1, key + "= took an empty value: " + written.violations());
      Assert.assertTrue(written.violations().get(0).contains(key), written.violations().get(0));
      Assert.assertTrue(written.violations().get(0).contains("accepts"),
          key + " = must still show the grammar it broke: " + written.violations().get(0));
    }
  }

  /** a value behind a switch that turns the feature off cannot take effect, so it cannot be written */
  @Test
  public void aChildBehindADisabledSwitchIsRefused() {
    ServerConfig parsed = config2("http2.pingEnabled", "false", "http2.pingInterval", "9s");
    Assert.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assert.assertTrue(parsed.violations().get(0).contains("http2.pingInterval"), parsed.violations().get(0));
    Assert.assertTrue(parsed.violations().get(0).contains("http2.pingEnabled"),
        "the message names the switch: " + parsed.violations().get(0));
    String message = Assert.expectThrows(IllegalStateException.class, parsed::validate).getMessage();
    Assert.assertTrue(message.contains("http2.pingEnabled = true"), "the refusal says what to flip: " + message);
  }

  /** keys that contradict each other, which no per-key range can see */
  @Test
  public void contradictingPairsAreRefused() {
    ServerConfig parsed = config2("connection.maxCount", "10", "connection.maxIdleCount", "50");
    Assert.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assert.assertTrue(parsed.violations().get(0).contains("connection.maxCount"), parsed.violations().get(0));

    ServerConfig tuned = config2("http2.autoTuneEnabled", "true", "http2.autoTuneMaxWindowSize", "16kb");
    Assert.assertEquals(tuned.violations().size(), 1,
        "an auto-tune ceiling under the initial window tunes nothing: " + tuned.violations());

    ServerConfig frames = config2("webSocket.maxFrameSize", "8mb", "webSocket.maxMessageSize", "1mb");
    Assert.assertEquals(frames.violations().size(), 1, "one frame must not outrun the message budget: " + frames.violations());
  }

  /**
   * a refused value is refused once, and the fallback it fell back to is not reported as if it had
   * been asked for: {@code maxIdleCount=0} already has its own problem line, and pairing the default
   * it fell back to against another key would tell the operator they wrote a number they never wrote
   */
  @Test
  public void aRefusedValueIsNotAlsoJudgedAsAPair() {
    ServerConfig parsed = config2("connection.maxCount", "100", "connection.maxIdleCount", "0");
    Assert.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assert.assertTrue(parsed.violations().get(0).contains("\"0\""),
        "the one problem must be about the value written: " + parsed.violations().get(0));
    Assert.assertFalse(parsed.violations().get(0).contains("pools more idle connections"),
        "the fallback default was paired against maxCount as if it had been written: " + parsed.violations().get(0));

    ServerConfig message = config2("webSocket.maxMessageSize", "0", "webSocket.maxFrameSize", "8mb");
    Assert.assertEquals(message.violations().size(), 1, message.violations().toString());
    Assert.assertTrue(message.violations().get(0).contains("\"0\""), message.violations().get(0));
  }

  /** a policy is a closed set, and the allow-list means nothing while the policy ignores origins */
  @Test
  public void aPolicyValueIsFromItsClosedSet() {
    Assert.assertEquals(config("webSocket.originPolicy", "requireMatch").getWebSocketOriginPolicy(), "requireMatch");
    ServerConfig bogus = config("webSocket.originPolicy", "paranoid");
    Assert.assertEquals(bogus.violations().size(), 1, bogus.violations().toString());
    Assert.assertTrue(bogus.violations().get(0).contains("requireMatchOrMissing"), "the refusal lists the choices it has");

    ServerConfig unpoliced = config("webSocket.allowedOrigins", "https://ok.example");
    Assert.assertEquals(unpoliced.violations().size(), 1,
        "a list behind the default policy is dead config: " + unpoliced.violations());
  }

  /** one error naming every mistake, so a stale deployment is fixed in one restart */
  @Test
  public void allViolationsReportTogether() {
    Properties props = new Properties();
    props.setProperty(PREFIX + "request.maxBodySize", "0");
    props.setProperty(PREFIX + "http2.maxFrameSize", "1");
    props.setProperty(PREFIX + "idleReclaim.enabled", "maybe");
    props.setProperty(PREFIX + "maxReqTimeSeconds", "30");
    String message = Assert.expectThrows(IllegalStateException.class, () -> ServerConfig.from(props).validate()).getMessage();
    Assert.assertTrue(message.contains("request.maxBodySize"), message);
    Assert.assertTrue(message.contains("http2.maxFrameSize"), message);
    Assert.assertTrue(message.contains("idleReclaim.enabled"), message);
    Assert.assertTrue(message.contains("maxReqTimeSeconds"), message);
    Assert.assertTrue(message.contains("4 problems"), message);
  }

  /** building the server is what fails, not reading the config */
  @Test
  public void serverBuildRejectsARefusedValue() {
    IllegalStateException failure = Assert.expectThrows(IllegalStateException.class,
        () -> ServerBuilder.http().port(0).config(config("webSocket.maxBufferedSize", "0"))
            .context("/", exchange -> exchange.sendResponseHeaders(204, -1)).build().start());
    Assert.assertTrue(failure.getMessage().contains("webSocket.maxBufferedSize"), failure.getMessage());
  }

  /** the table is the documentation, so it has to be readable rather than merely present */
  @Test
  public void describeListsEveryKeyWithItsUnits() {
    String text = ServerConfig.describe();
    for (ConfigKey key : ConfigKey.values()) {
      Assert.assertTrue(text.contains(key.fullName()), text);
      Assert.assertTrue(text.contains("accepts"), key.fullName() + " must say what it accepts");
      Assert.assertTrue(text.contains("meaning"), key.fullName() + " must say what it is for");
    }
    Assert.assertTrue(text.contains(String.valueOf(ConfigKey.values().size())), "the count tells a reader nothing was dropped");
  }

  /**
   * {@code 0} is refused with or without a unit, and the refusal names the way this key is actually
   * switched off: its gate for an amount, -1 for a ceiling, nothing at all for a key that has neither
   */
  @Test
  public void zeroIsRefusedHoweverItIsSpelled() {
    for (String[] row : new String[][] {{"connection.bufferSize", "512b", ""}, {"http2.maxFrameSize", "16kb", ""},
        {"ssl.handshakeTimeout", "1ms", ""}, {"http2.autoTuneMaxWindowSize", "1b", "http2.autoTuneEnabled"}}) {
      for (String zero : new String[] {"0", "0" + byPath(row[0]).kind.baseSymbol()}) {
        ServerConfig parsed = live(row[0], zero);
        Assert.assertEquals(parsed.violations().size(), 1, row[0] + "=" + zero + ": " + parsed.violations());
        String message = parsed.violations().get(0);
        if (row[2].isEmpty()) {
          Assert.assertTrue(message.contains("the smallest it takes is " + row[1]), message);
          Assert.assertFalse(message.contains("switch"), row[0] + " has no switch to blame: " + message);
        } else {
          Assert.assertTrue(message.contains(row[2] + " = false"), message);
        }
      }
    }
    // a ceiling says -1, and a key where zero is a real setting keeps it
    Assert.assertTrue(live("request.maxBodySize", "0").violations().get(0).contains("-1 is the spelling"),
        "a ceiling offers its own sentinel");
    for (String key : new String[] {"connection.drainSize", "http2.initialWindowSize", "http2.headerTableSize"}) {
      Assert.assertEquals(live(key, "0").violations(), List.of(), key + "=0 is a setting, not a mistake");
    }
    Assert.assertEquals(config2("idleReclaim.gcEnabled", "true", "idleReclaim.minReturnSize", "0mb").violations(), List.of(),
        "minReturnSize=0 means any reclaimed heap is worth reporting");
  }

  /** {@code none} is the whole list, never an entry inside one, and a comma has to be followed by something */
  @Test
  public void anOriginListIsEitherOriginsOrNone() {
    Assert.assertEquals(config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", "none").violations(),
        List.of(), "the policy needs a list, but none on its own still says no origins");
    for (String[] row : new String[][] {{"none,https://ok.example", "none"}, {"https://ok.example,", "an empty entry"},
        {"https://a.com,,https://b.com", "an empty entry"}, {"https://a.com,,https://b.com,", "2 empty entries"},
        {"none,,x", "none and an empty entry"}, {"none,,", "none and 2 empty entries"}}) {
      ServerConfig parsed = config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", row[0]);
      Assert.assertEquals(parsed.violations().size(), 1,
          row[0] + " reported " + parsed.violations().size() + " problems: " + parsed.violations());
      Assert.assertTrue(parsed.violations().get(0).contains("stand alone"), parsed.violations().get(0));
      // the one block says which token was the mistake, so a list of ten does not have to be read twice
      Assert.assertTrue(parsed.violations().get(0).contains("this one has " + row[1]),
          row[0] + " does not name what it found: " + parsed.violations().get(0));
    }
    ServerConfig mixed =
        config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", "none,https://ok.example");
    Assert.assertFalse(mixed.getWebSocketAllowedOrigins().contains("none"),
        "a refused entry must not be kept: " + mixed.getWebSocketAllowedOrigins());
  }

  /** one wrong value is one problem: a switch nobody spelled does not also make its children guilty */
  @Test
  public void aRefusedSwitchDoesNotBlameItsChildren() {
    ServerConfig parsed = config2("idleReclaim.enabled", "yes", "idleReclaim.quietDuration", "60s");
    Assert.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assert.assertTrue(parsed.violations().get(0).contains("idleReclaim.enabled"), parsed.violations().get(0));
    Assert.assertTrue(parsed.violations().get(0).contains("not supported"), parsed.violations().get(0));
  }

  /**
   * a rename that changed meaning has to still explain itself: an inverted flag, an old number that
   * was really a switch, and a boolean that became one of three policies. the superseded spellings
   * are gone from the registry, so the explanation lives on the row and shows in the row's own
   * refusal - which is the only place a migrator can still be told that the new key does not mean
   * what the old one meant
   */
  @Test
  public void aKeyThatChangedMeaningExplainsItsTrap() {
    for (String[] row : new String[][] {{"http2.flushDelayEnabled", "yes", "inverted"},
        {"http2.preRenderedInlineEnabled", "yes", "inverted"}, {"http2.autoTuneMaxWindowSize", "5s", "0 meant off"},
        {"webSocket.originPolicy", "true", "requireMatchOrMissing"}}) {
      ServerConfig written = config(row[0], row[1]);
      Assert.assertEquals(written.violations().size(), 1, row[0] + "=" + row[1] + ": " + written.violations());
      String message = written.violations().get(0);
      Assert.assertTrue(message.contains(row[2]), row[0] + " does not explain the trap: " + message);
      Assert.assertTrue(message.contains("accepts") && message.contains("range"),
          row[0] + " refuses without showing its grammar: " + message);
    }
  }

  private static ServerConfig config2(String keyA, String valueA, String keyB, String valueB) {
    Properties props = new Properties();
    props.setProperty(PREFIX + keyA, valueA);
    props.setProperty(PREFIX + keyB, valueB);
    return ServerConfig.from(props);
  }

}
