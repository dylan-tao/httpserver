package com.beeico.bixi;

import com.beeico.bixi.api.ConfigKey;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * What a key accepts is decided by its suffix, and a value that does not fit is a startup failure
 * rather than a repair: {@code connection.bufferSize=16kb} is 16384 bytes because a magnitude carries
 * its unit (a bare {@code 16} is refused), {@code 0} is a plain zero and never the "no ceiling"
 * sentinel (that is {@code -1}), and a key nobody recognized is a recorded violation, not "use the
 * default". Parsing
 * never throws - an uncaught exception inside the static {@code DEFAULT} initializer would surface as
 * {@code ExceptionInInitializerError} and brick the library for the whole JVM - so every refusal
 * is recorded, and one call to {@link ServerConfig#validate()} names all of them with the full
 * dotted key, the units it accepts, its range, its default and what it is for.
 */
public class ServerConfigHardeningTest {

  private static final String PREFIX = ConfigKey.PREFIX + ".";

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
    Assertions.assertEquals(live(key, written).violations(), List.of(), key + "=" + written + " should have been accepted");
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
      Assertions.assertEquals(parsed.violations().size(), 1, pair[0] + "=" + pair[1] + " carries no unit");
      Assertions.assertTrue(parsed.violations().getFirst().contains("carries no unit"), parsed.violations().getFirst());
      Assertions.assertTrue(parsed.violations().getFirst().contains(PREFIX + pair[0]), "the message must name the full key");
      Assertions.assertThrows(IllegalStateException.class, parsed::validate);
    }
  }

  /** a count is the one kind written bare, and it refuses a unit for the same reason */
  @Test
  public void aCountIsBareAndRefusesAUnit() {
    Assertions.assertEquals(value("connection.maxCount", "500"), 500);
    Assertions.assertEquals(value("request.maxHeaderCount", "200"), 200);
    ServerConfig parsed = config("connection.maxCount", "500kb");
    Assertions.assertEquals(parsed.violations().size(), 1, "a count has no unit to interpret: " + parsed.violations());
    Assertions.assertTrue(parsed.violations().getFirst().contains("a count carries no unit"), parsed.violations().getFirst());
  }

  /** the suffix picks the family, so a size written as a time is called out as that mistake */
  @Test
  public void unitsAreReadInTheFamilyTheSuffixPromises() {
    Assertions.assertEquals(value("connection.bufferSize", "16kb"), 16384);
    Assertions.assertEquals(value("connection.bufferSize", "1mb"), 1048576);
    Assertions.assertEquals(value("request.timeout", "2m"), 120000);
    Assertions.assertEquals(value("request.timeout", "500ms"), 500);
    Assertions.assertEquals(value("idleReclaim.quietDuration", "5m"), 300000);
    Assertions.assertEquals(value("form.maxSize", "10mb"), 10485760);

    ServerConfig sizeWithTime = config("connection.bufferSize", "16s");
    Assertions.assertEquals(sizeWithTime.violations().size(), 1);
    Assertions.assertTrue(sizeWithTime.violations().getFirst().contains("carries a time unit"),
        sizeWithTime.violations().getFirst());
    ServerConfig timeWithSize = config("request.timeout", "16mb");
    Assertions.assertEquals(timeWithSize.violations().size(), 1);
    Assertions.assertTrue(timeWithSize.violations().getFirst().contains("carries a size unit"),
        timeWithSize.violations().getFirst());
  }

  /** 0 is not a spelling of unlimited, so it fails startup instead of meaning "no ceiling" */
  @Test
  public void zeroCeilingFailsStartup() {
    ServerConfig parsed = config("request.timeout", "0");
    Assertions.assertEquals(parsed.violations().size(), 1);
    String message = Assertions.assertThrows(IllegalStateException.class, parsed::validate).getMessage();
    Assertions.assertTrue(message.contains("request.timeout"), message);
    Assertions.assertEquals(config("request.timeout", "-1").getRequestTimeout(), ServerConfig.UNLIMITED);
    Assertions.assertEquals(config("request.timeout", "5s").getRequestTimeout(), 5000);
  }

  /**
   * the protected-zero rule read off the registry instead of a copied list: every ceiling refuses 0
   * in each spelling its kind accepts, and every key whose role says 0 is a real value takes it as
   * written. a new key cannot join the table without its role being exercised here
   */
  @Test
  public void zeroIsProtectedAcrossCeilingKeys() {
    int ceilings = 0;
    int zeroes = 0;
    for (ConfigKey key : ConfigKey.values()) {
      if (key.role == ConfigKey.Role.LIMIT) {
        for (String zero : zeroSpellings(key.kind, false)) {
          ceilings++;
          ServerConfig parsed = live(key.path, zero);
          Assertions.assertEquals(parsed.violations().size(), 1, key.path + "=" + zero + ": " + parsed.violations());
          Assertions.assertTrue(parsed.violations().getFirst().contains("is refused"), parsed.violations().getFirst());
          Assertions.assertThrows(IllegalStateException.class, parsed::validate);
        }
      } else if (key.role == ConfigKey.Role.ZERO_OK) {
        zeroes++;
        String canonical = zeroSpellings(key.kind, true).getFirst();
        Assertions.assertTrue(live(key.path, canonical).violations().isEmpty(), key.path + " must honour a written zero");
        // and it is the written zero that arrives, not a near-miss: "no violation" alone would also
        // be true of a key whose reader silently falls back to its default
        Assertions.assertEquals(value(key.path, canonical), 0L, key.path + "=" + canonical + " did not read back as zero");
      }
    }
    Assertions.assertTrue(ceilings > 10, "the table has ceilings to protect, saw " + ceilings);
    Assertions.assertTrue(zeroes >= 4, "the table has keys whose zero means something, saw " + zeroes);
  }

  /** how zero is written for a kind: the bare digit, and the unit spellings a quantity accepts */
  private static List<String> zeroSpellings(ConfigKey.Kind kind, boolean canonicalOnly) {
    List<String> spelled = switch (kind) {
      case SIZE -> List.of("0b", "0kb");
      case TIMEOUT, INTERVAL, DURATION -> List.of("0ms", "0s");
      default -> List.of("0");
    };
    if (canonicalOnly) {
      return List.of(spelled.getFirst());
    }
    return spelled.isEmpty() || spelled.getFirst().equals("0") ? spelled
        : java.util.stream.Stream.concat(List.of("0").stream(), spelled.stream()).toList();
  }

  /** -1 is the only negative spelling, and it means unlimited only where a ceiling is meaningful */
  @Test
  public void minusOneIsTheOnlyNegativeSpelling() {
    Assertions.assertEquals(config("request.maxBodySize", "-2").violations().size(), 1);
    Assertions.assertThrows(IllegalStateException.class, config("request.maxBodySize", "-2")::validate);
    Assertions.assertEquals(config("request.maxBodySize", "-1").getRequestMaxBodySize(), ServerConfig.UNLIMITED);
    Assertions.assertEquals(config("webSocket.maxBufferedSize", "-1").getWebSocketMaxBufferedSize(), ServerConfig.UNLIMITED);
    // a rate or a working budget has no "unlimited" to mean, whatever its row says otherwise
    int budgets = 0;
    for (ConfigKey key : ConfigKey.values()) {
      if (key.role == ConfigKey.Role.AMOUNT || key.role == ConfigKey.Role.ZERO_OK) {
        budgets++;
        ServerConfig parsed = live(key.path, "-1");
        Assertions.assertEquals(parsed.violations().size(), 1, key.path + "=-1 must be refused");
        Assertions.assertTrue(parsed.violations().getFirst().contains("-1 is a ceiling, and this key is not one"),
            parsed.violations().getFirst());
      }
    }
    Assertions.assertTrue(budgets > 10, "the table has amounts to guard, saw " + budgets);
  }

  /**
   * -1 is a word, not a magnitude: scaling "-1kb" onto the sentinel meant a value nobody wrote became
   * "no ceiling", so a unit on the sentinel is refused as the grammar error it is, at every scale.
   */
  @Test
  public void aSentinelCarriesNoUnit() {
    int quantities = 0;
    for (ConfigKey key : ConfigKey.values()) {
      if (!key.kind.quantity()) {
        continue;
      }
      quantities++;
      String larger = key.kind == ConfigKey.Kind.SIZE ? "-1kb" : "-1s";
      for (String written : new String[] {"-1" + key.kind.baseSymbol(), larger}) {
        ServerConfig parsed = config(key.path, written);
        Assertions.assertEquals(parsed.violations().size(), 1, key.path + "=" + written + " must be refused");
        Assertions.assertTrue(parsed.violations().getFirst().contains("puts a unit on the sentinel"),
            key.path + "=" + written + ": " + parsed.violations().getFirst());
      }
    }
    Assertions.assertTrue(quantities > 20, "the table has unit-bearing keys to guard, saw " + quantities);
  }

  /** an enable switch is a boolean: 0, -1 and "yes" are all refusals, not spellings of false */
  @Test
  public void enableSwitchesMustBeBoolean() {
    int switches = 0;
    for (ConfigKey key : ConfigKey.values()) {
      if (key.kind != ConfigKey.Kind.SWITCH) {
        continue;
      }
      switches++;
      for (String value : new String[] {"yes", "1", "0", "-1", "on"}) {
        ServerConfig parsed = config(key.path, value);
        Assertions.assertEquals(parsed.violations().size(), 1, key.path + "=" + value + " must be refused");
        Assertions.assertTrue(parsed.violations().getFirst().contains("true or false"), parsed.violations().toString());
      }
      Assertions.assertTrue(config(key.path, "TRUE").violations().isEmpty(), key.path + " must accept true in any case");
      Assertions.assertTrue(config(key.path, "false").violations().isEmpty(), key.path + " must accept false");
    }
    Assertions.assertTrue(switches >= 8, "the table has switches to guard, saw " + switches);
  }

  /**
   * the promise every config-backed constant makes: the row's default, read in
   * the base unit the kind promises, is the exact number the code hardcoded before it moved into
   * the table. an operator who
   * configures nothing must not be able to tell the difference.
   */
  @Test
  public void aConvertedDefaultIsTheNumberItReplaced() {
    Assertions.assertEquals(ConfigKey.CONNECTION_BUFFER_SIZE.defaultBase, 16_384);
    Assertions.assertEquals(ConfigKey.CONNECTION_DRAIN_TIMEOUT.defaultBase, 5_000);
    Assertions.assertEquals(ConfigKey.WEBSOCKET_CLOSE_HANDSHAKE_TIMEOUT.defaultBase, 10_000);
    Assertions.assertEquals(ConfigKey.PROXY_CONNECT_TIMEOUT.defaultBase, 30_000);
    Assertions.assertEquals(ConfigKey.PROXY_UPSTREAM_RESPONSE_TIMEOUT.defaultBase, 60_000);
    Assertions.assertEquals(ConfigKey.PROXY_TUNNEL_SILENCE_DURATION.defaultBase, 30_000);
    Assertions.assertEquals(ConfigKey.PROXY_MAX_IDLE_PER_HOST_COUNT.defaultBase, 8);
    Assertions.assertEquals(ConfigKey.PROXY_MAX_IDLE_HOST_COUNT.defaultBase, 64);
    Assertions.assertEquals(ConfigKey.PROXY_IDLE_RETENTION_DURATION.defaultBase, 30_000);
    Assertions.assertEquals(ConfigKey.PROXY_MAX_HEADER_BLOCK_SIZE.defaultBase, 256 * 1024);
    // renamed rows keep their value, only the spelling and the kind moved
    Assertions.assertEquals(ConfigKey.CONNECTION_IDLE_DURATION.defaultBase, 60_000);
    Assertions.assertTrue(ConfigKey.DISPATCH_VIRTUAL_THREAD_ENABLED.readBoolean(new Properties(), new ArrayList<>()));
  }

  /** a hard range is enforced, not clamped: the operator hears about it before the traffic does */
  @Test
  public void protocolRangesFailStartup() {
    Assertions.assertEquals(config("http2.maxFrameSize", "100b").violations().size(), 1, "below the RFC 9113 minimum");
    Assertions.assertEquals(config("http2.maxFrameSize", "16777216b").violations().size(), 1, "above the RFC 9113 maximum");
    Assertions.assertEquals(config("connection.bufferSize", "16b").violations().size(), 1, "below the allocation floor");
    Assertions.assertEquals(config("http2.connectionWindowSize", "1024b").violations().size(), 1, "below the RFC 9113 default");
    Assertions.assertEquals(config("http2.maxFrameSize", "16kb").violations(), List.of(), "the floor itself is legal");
    Assertions.assertEquals(config("connection.bufferSize", "16kb").violations(), List.of(), "the default is legal");
  }

  /** a name that no key answers to is a failure, and it says what it probably meant */
  @Test
  public void anUnreadKeyFailsInsteadOfDefaulting() {
    ServerConfig typo = config("connection.maxConnectonCount", "100");
    Assertions.assertEquals(typo.violations().size(), 1, typo.violations().toString());
    Assertions.assertTrue(typo.violations().getFirst().contains("matches no setting"), typo.violations().getFirst());
    Assertions.assertTrue(typo.violations().getFirst().contains("connection.maxCount"),
        "a typo gets a suggestion: " + typo.violations().getFirst());

    // with no rename table, a key is reachable only under the spelling the registry declares. each
    // registered key is therefore also probed under the three shapes an operator might guess - the
    // bare leaf, an underscore-joined form, and a leaf carrying the unit that belongs in the value.
    // every one of them is an unread key, refused with a pointer to the dictionary the parser cannot
    // consult
    for (ConfigKey key : ConfigKey.values()) {
      String leaf = key.path.substring(key.path.indexOf('.') + 1);
      for (String guessed : new String[] {leaf, key.path.replace('.', '_'), leaf + "Millis"}) {
        ServerConfig unmapped = config(guessed, "65536");
        Assertions.assertEquals(unmapped.violations().size(), 1, guessed + ": " + unmapped.violations());
        Assertions.assertTrue(unmapped.violations().getFirst().contains("matches no setting"),
            unmapped.violations().getFirst());
        Assertions.assertTrue(unmapped.violations().getFirst().contains("ServerConfig.describe()"),
            guessed + " is refused with a pointer to the key list: " + unmapped.violations().getFirst());
        Assertions.assertTrue(
            Assertions.assertThrows(IllegalStateException.class, unmapped::validate).getMessage().contains(guessed),
            guessed + " must be named in the startup failure");
      }
    }
  }

  /**
   * an application-wide property bag carrying the application's own keys beside this library's is the
   * normal way to build a server. Prefixing every bare name in it made checkNames report
   * {@code beeico.bixi.server.port} as an unread setting, so validate() refused a server whose own
   * settings were perfectly configured - over a key it never reads and was never meant to own
   */
  @Test
  public void foreignKeysInTheSameBagAreLeftAlone() {
    Properties props = new Properties();
    props.setProperty("server.port", "8080");
    props.setProperty("spring.application.name", "demo");
    props.setProperty("connection.bufferSize", "32kb");
    ServerConfig parsed = ServerConfig.from(props);
    Assertions.assertEquals(parsed.violations(), List.of(), parsed.violations().toString());
    Assertions.assertEquals(parsed.getConnectionBufferSize(), 32 * 1024, "the name that is ours still applies");

    // inside a namespace this library owns, a bare name IS one of ours: silently
    // ignoring the misspelling is the failure checkNames exists to catch
    Properties mistyped = new Properties();
    mistyped.setProperty("connection.maxConnectonCount", "100");
    Assertions.assertEquals(ServerConfig.from(mistyped).violations().size(), 1,
        "a typo in our own namespace must still be reported");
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
      Assertions.assertEquals(written.violations().size(), 1, key + "= took an empty value: " + written.violations());
      Assertions.assertTrue(written.violations().getFirst().contains(key), written.violations().getFirst());
      Assertions.assertTrue(written.violations().getFirst().contains("accepts"),
          key + " = must still show the grammar it broke: " + written.violations().getFirst());
    }
  }

  /** a value behind a switch that turns the feature off cannot take effect, so it cannot be written */
  @Test
  public void aChildBehindADisabledSwitchIsRefused() {
    ServerConfig parsed = config2("idleReclaim.gcEnabled", "false", "idleReclaim.gcPauseDuration", "9s");
    Assertions.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assertions.assertTrue(parsed.violations().getFirst().contains("idleReclaim.gcPauseDuration"),
        parsed.violations().getFirst());
    Assertions.assertTrue(parsed.violations().getFirst().contains("idleReclaim.gcEnabled"),
        "the message names the switch: " + parsed.violations().getFirst());
    String message = Assertions.assertThrows(IllegalStateException.class, parsed::validate).getMessage();
    Assertions.assertTrue(message.contains("idleReclaim.gcEnabled = true"), "the refusal says what to flip: " + message);
  }

  /** keys that contradict each other, which no per-key range can see */
  @Test
  public void contradictingPairsAreRefused() {
    ServerConfig parsed = config2("connection.maxCount", "10", "connection.maxIdleCount", "50");
    Assertions.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assertions.assertTrue(parsed.violations().getFirst().contains("connection.maxCount"), parsed.violations().getFirst());

    ServerConfig tuned = config("http2.autoTuneMaxWindowSize", "16kb");
    Assertions.assertEquals(tuned.violations().size(), 1,
        "an auto-tune ceiling under the initial window tunes nothing: " + tuned.violations());

    ServerConfig frames = config2("webSocket.maxFrameSize", "8mb", "webSocket.maxMessageSize", "1mb");
    Assertions.assertEquals(frames.violations().size(), 1,
        "one frame must not outrun the message budget: " + frames.violations());
  }

  /**
   * a refused value is refused once, and the fallback it fell back to is not reported as if it had
   * been asked for: {@code maxIdleCount=0} already has its own problem line, and pairing the default
   * it fell back to against another key would tell the operator they wrote a number they never wrote
   */
  @Test
  public void aRefusedValueIsNotAlsoJudgedAsAPair() {
    ServerConfig parsed = config2("connection.maxCount", "100", "connection.maxIdleCount", "0");
    Assertions.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assertions.assertTrue(parsed.violations().getFirst().contains("\"0\""),
        "the one problem must be about the value written: " + parsed.violations().getFirst());
    Assertions.assertFalse(parsed.violations().getFirst().contains("pools more idle connections"),
        "the fallback default was paired against maxCount as if it had been written: " + parsed.violations().getFirst());

    ServerConfig message = config2("webSocket.maxMessageSize", "0", "webSocket.maxFrameSize", "8mb");
    Assertions.assertEquals(message.violations().size(), 1, message.violations().toString());
    Assertions.assertTrue(message.violations().getFirst().contains("\"0\""), message.violations().getFirst());
  }

  /** a policy is a closed set, and the allow-list means nothing while the policy ignores origins */
  @Test
  public void aPolicyValueIsFromItsClosedSet() {
    Assertions.assertEquals(config("webSocket.originPolicy", "requireMatch").getWebSocketOriginPolicy(), "requireMatch");
    ServerConfig bogus = config("webSocket.originPolicy", "paranoid");
    Assertions.assertEquals(bogus.violations().size(), 1, bogus.violations().toString());
    Assertions.assertTrue(bogus.violations().getFirst().contains("requireMatchOrMissing"),
        "the refusal lists the choices it has");

    ServerConfig unpoliced = config("webSocket.allowedOrigins", "https://ok.example");
    Assertions.assertEquals(unpoliced.violations().size(), 1,
        "a list behind the default policy is dead config: " + unpoliced.violations());
  }

  /** one error naming every mistake, so a stale deployment is fixed in one restart */
  @Test
  public void allViolationsReportTogether() {
    Properties props = new Properties();
    props.setProperty(PREFIX + "request.maxBodySize", "0");
    props.setProperty(PREFIX + "http2.maxFrameSize", "1");
    props.setProperty(PREFIX + "idleReclaim.enabled", "maybe");
    // the unit-in-leaf shape: a name no key answers to, refused like any other unread key
    props.setProperty(PREFIX + "request.timeoutMillis", "30");
    String message =
        Assertions.assertThrows(IllegalStateException.class, () -> ServerConfig.from(props).validate()).getMessage();
    Assertions.assertTrue(message.contains("request.maxBodySize"), message);
    Assertions.assertTrue(message.contains("http2.maxFrameSize"), message);
    Assertions.assertTrue(message.contains("idleReclaim.enabled"), message);
    Assertions.assertTrue(message.contains("request.timeoutMillis"), message);
    Assertions.assertTrue(message.contains("4 problems"), message);
  }

  /** building the server is what fails, not reading the config */
  @Test
  public void serverBuildRejectsARefusedValue() {
    IllegalStateException failure = Assertions.assertThrows(IllegalStateException.class,
        () -> ServerBuilder.http().port(0).config(config("webSocket.maxBufferedSize", "0"))
            .context("/", exchange -> exchange.sendResponseHeaders(204, -1)).build().start());
    Assertions.assertTrue(failure.getMessage().contains("webSocket.maxBufferedSize"), failure.getMessage());
  }

  /**
   * the table is the documentation, so it has to be readable rather than merely present. the output is
   * cut into one block per key before anything is asserted: {@code contains("accepts")} on the joined
   * text is satisfied by the first key alone, so a block that lost its units - or carried another
   * key's - passed while the dictionary lied
   */
  @Test
  public void describeListsEveryKeyWithItsUnits() {
    java.util.Map<String, String> blocks = describeBlocks();
    Assertions.assertEquals(blocks.size(), ConfigKey.values().size(), "every key gets exactly one block");
    for (ConfigKey key : ConfigKey.values()) {
      String block = blocks.get(key.fullName());
      Assertions.assertNotNull(block, key.fullName() + " has no block in describe()");
      Assertions.assertTrue(block.contains("accepts  " + key.kind.units()),
          key.fullName() + " does not state its units:\n" + block);
      Assertions.assertTrue(block.contains("range    " + key.rangeText()),
          key.fullName() + " does not state its range:\n" + block);
      Assertions.assertTrue(block.contains("default  "), key.fullName() + " does not state its default:\n" + block);
      Assertions.assertTrue(block.contains("meaning  " + key.description),
          key.fullName() + " does not say what it is for:\n" + block);
      // the two lines a block may only carry when the row really has them (the range line already
      // matches verbatim, so a sentinel on a role that forbids one cannot hide there)
      Assertions.assertEquals(block.contains("needs    "), key.gatePath != null, key.fullName() + "'s gate wording:\n" + block);
      Assertions.assertEquals(block.contains("note     "), key.note != null, key.fullName() + "'s note:\n" + block);
    }
    Assertions.assertTrue(ServerConfig.describe().contains(String.valueOf(ConfigKey.values().size())),
        "the count tells a reader nothing was dropped");
  }

  /** describe() cut into full-key-name to block, the header lines having no registered name to key on */
  private static java.util.Map<String, String> describeBlocks() {
    java.util.Set<String> names =
        ConfigKey.values().stream().map(ConfigKey::fullName).collect(java.util.stream.Collectors.toSet());
    java.util.Map<String, String> blocks = new java.util.LinkedHashMap<>();
    String current = null;
    StringBuilder body = null;
    for (String line : ServerConfig.describe().lines().toList()) {
      if (names.contains(line)) {
        if (current != null) {
          blocks.put(current, body.toString());
        }
        current = line;
        body = new StringBuilder();
      } else if (current != null) {
        body.append(line).append('\n');
      }
    }
    if (current != null) {
      blocks.put(current, body.toString());
    }
    return blocks;
  }

  /**
   * {@code 0} is refused with or without a unit, and the refusal names the way this key is actually
   * switched off: its gate for an amount, -1 for a ceiling, nothing at all for a key that has neither
   */
  @Test
  public void zeroIsRefusedHoweverItIsSpelled() {
    for (String[] row : new String[][] {{"connection.bufferSize", "512b", ""}, {"http2.maxFrameSize", "16kb", ""},
        {"ssl.handshakeTimeout", "1ms", ""}, {"idleReclaim.quietDuration", "1ms", "idleReclaim.enabled"}}) {
      for (String zero : new String[] {"0", "0" + byPath(row[0]).kind.baseSymbol()}) {
        ServerConfig parsed = live(row[0], zero);
        Assertions.assertEquals(parsed.violations().size(), 1, row[0] + "=" + zero + ": " + parsed.violations());
        String message = parsed.violations().getFirst();
        if (row[2].isEmpty()) {
          Assertions.assertTrue(message.contains("the smallest it takes is " + row[1]), message);
          Assertions.assertFalse(message.contains("switch"), row[0] + " has no switch to blame: " + message);
        } else {
          Assertions.assertTrue(message.contains(row[2] + " = false"), message);
        }
      }
    }
    // a ceiling says -1, and a key where zero is a real setting keeps it
    Assertions.assertTrue(live("request.maxBodySize", "0").violations().getFirst().contains("-1 is the spelling"),
        "a ceiling offers its own sentinel");
    for (String key : new String[] {"connection.drainSize", "http2.headerTableSize", "http2.autoTuneMaxWindowSize"}) {
      Assertions.assertEquals(live(key, "0").violations(), List.of(), key + "=0 is a setting, not a mistake");
    }
    // the advertised h2 stream window is the only credit the replenisher ever grants, so 0 is not a
    // setting but a stalled request body for every stream
    Assertions.assertTrue(live("http2.initialWindowSize", "0").violations().getFirst().contains("the smallest it takes is 1b"),
        "initialWindowSize=0 must be refused at its floor: " + live("http2.initialWindowSize", "0").violations());
    Assertions.assertEquals(config2("idleReclaim.gcEnabled", "true", "idleReclaim.minReturnSize", "0mb").violations(),
        List.of(), "minReturnSize=0 means any reclaimed heap is worth reporting");
  }

  /**
   * two h2 features carry their switch in their own value: a cadence of {@code -1} sends no PING, a
   * ceiling of {@code 0b} tunes nothing. Neither key takes a separate enabled switch, and the words
   * that used to switch them off are no longer keys at all.
   */
  @Test
  public void offIsAValueOfTheKeyItTurnsOff() {
    ServerConfig silent = config("http2.pingInterval", "-1");
    Assertions.assertEquals(silent.violations(), List.of(), "no probing must be writable: " + silent.violations());
    Assertions.assertEquals(silent.getHttp2PingInterval(), -1);

    ServerConfig fixed = config("http2.autoTuneMaxWindowSize", "0b");
    Assertions.assertEquals(fixed.violations(), List.of(), "no tuning must be writable: " + fixed.violations());
    Assertions.assertEquals(fixed.getHttp2AutoTuneMaxWindowSize(), 0);

    // a ceiling below the initial window tunes nothing, which is a mistake while tuning is meant to
    // run - and the whole point while it is off
    Assertions.assertEquals(config2("http2.autoTuneMaxWindowSize", "0b", "http2.initialWindowSize", "64kb").violations(),
        List.of(), "an off ceiling is not judged as a working ceiling");

    Assertions.assertTrue(live("http2.pingInterval", "0").violations().getFirst().contains("-1 is the spelling"),
        "the refusal points at this key's sentinel: " + live("http2.pingInterval", "0").violations().getFirst());

    for (String gone : new String[] {"http2.pingEnabled", "http2.autoTuneEnabled"}) {
      ServerConfig written = config(gone, "false");
      Assertions.assertEquals(written.violations().size(), 1, gone + " is not a key: " + written.violations());
      Assertions.assertTrue(written.violations().getFirst().contains("matches no setting"), written.violations().getFirst());
    }
  }

  /** {@code none} is the whole list, never an entry inside one, and a comma has to be followed by something */
  @Test
  public void anOriginListIsEitherOriginsOrNone() {
    Assertions.assertEquals(config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", "none").violations(),
        List.of(), "the policy needs a list, but none on its own still says no origins");
    for (String[] row : new String[][] {{"none,https://ok.example", "none"}, {"https://ok.example,", "an empty entry"},
        {"https://a.com,,https://b.com", "an empty entry"}, {"https://a.com,,https://b.com,", "2 empty entries"},
        {"none,,x", "none and an empty entry"}, {"none,,", "none and 2 empty entries"}}) {
      ServerConfig parsed = config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", row[0]);
      Assertions.assertEquals(parsed.violations().size(), 1,
          row[0] + " reported " + parsed.violations().size() + " problems: " + parsed.violations());
      Assertions.assertTrue(parsed.violations().getFirst().contains("stand alone"), parsed.violations().getFirst());
      // the one block says which token was the mistake, so a list of ten does not have to be read twice
      Assertions.assertTrue(parsed.violations().getFirst().contains("this one has " + row[1]),
          row[0] + " does not name what it found: " + parsed.violations().getFirst());
    }
    ServerConfig mixed =
        config2("webSocket.originPolicy", "requireMatch", "webSocket.allowedOrigins", "none,https://ok.example");
    Assertions.assertFalse(mixed.getWebSocketAllowedOrigins().contains("none"),
        "a refused entry must not be kept: " + mixed.getWebSocketAllowedOrigins());
  }

  /** one wrong value is one problem: a switch nobody spelled does not also make its children guilty */
  @Test
  public void aRefusedSwitchDoesNotBlameItsChildren() {
    ServerConfig parsed = config2("idleReclaim.enabled", "yes", "idleReclaim.quietDuration", "60s");
    Assertions.assertEquals(parsed.violations().size(), 1, parsed.violations().toString());
    Assertions.assertTrue(parsed.violations().getFirst().contains("idleReclaim.enabled"), parsed.violations().getFirst());
    Assertions.assertTrue(parsed.violations().getFirst().contains("not supported"), parsed.violations().getFirst());
  }

  /**
   * a row that carries a trap warning shows it where the operator is already looking. The refusal
   * repeats the row's note next to its grammar and range, so the value that was refused also explains
   * the mistake the key is easy to make - which is the only guidance a table with no rename aliases has
   * to offer
   */
  @Test
  public void aRowWithATrapWarningShowsItInItsRefusal() {
    int warned = 0;
    for (ConfigKey key : ConfigKey.values()) {
      if (key.note == null) {
        continue;
      }
      warned++;
      ServerConfig written = live(key.path, aValueThisKindCannotTake(key.kind));
      Assertions.assertEquals(written.violations().size(), 1, key.path + " must refuse " + aValueThisKindCannotTake(key.kind));
      String message = written.violations().getFirst();
      Assertions.assertTrue(message.contains(key.note), key.path + " does not show its own warning: " + message);
      Assertions.assertTrue(message.contains("accepts") && message.contains("range"),
          key.path + " refuses without showing its grammar: " + message);
    }
    Assertions.assertTrue(warned >= 4, "the table carries trap warnings to show, saw " + warned);
  }

  /** a value the kind cannot accept for any role, so the refusal is about the grammar */
  private static String aValueThisKindCannotTake(ConfigKey.Kind kind) {
    return switch (kind) {
      case SIZE -> "5s";
      case TIMEOUT, INTERVAL, DURATION -> "5x";
      case COUNT -> "5kb";
      case LIST -> "";
      default -> "yes";
    };
  }

  private static ServerConfig config2(String keyA, String valueA, String keyB, String valueB) {
    Properties props = new Properties();
    props.setProperty(PREFIX + keyA, valueA);
    props.setProperty(PREFIX + keyB, valueB);
    return ServerConfig.from(props);
  }

}
