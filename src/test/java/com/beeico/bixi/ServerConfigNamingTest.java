package com.beeico.bixi;

import com.beeico.bixi.api.ConfigKey;
import com.beeico.bixi.api.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A key's suffix is the validator, not a comment on it: {@code Size} promises the value carries
 * bytes, {@code Count} promises it carries nothing, {@code Enabled} promises a boolean. The unit
 * moved out of the name and into the value, so a name that still spells one - {@code ...Millis},
 * {@code ...Mb} - is a key that claims a rule it does not enforce.
 * <p>A leaf suffix that disagreed with its declared kind, or a name that still spelled its unit, could
 * not survive to be asserted on: {@code ConfigKey.checkRow()} rejects such a row while the registry is
 * being built, so the grammar is one decision made where the key is written. What remains here is what
 * only the whole table can show - that every key has a getter of exactly one shape, that the docs and
 * the generated metadata are renderings of the registry, and that config is read from a server.
 */
public class ServerConfigNamingTest {

  /**
   * a domain then one leaf, always both: a bare leaf is a setting nobody can group, and the layering
   * stops before it becomes a path nobody types correctly
   */
  private static final Pattern DOT_LAYERED_CAMEL = Pattern.compile("[a-z][A-Za-z0-9]*\\.[a-z][A-Za-z0-9]*");

  /**
   * the registry's row count, spelled here on purpose: adding a key is also a README row, a
   * role-group list and a metadata row, so the number moves in the same commit as the table or the
   * build says which of those was forgotten
   */
  private static final int KEY_COUNT = 59;

  private static List<ConfigKey> table() {
    List<ConfigKey> all = ConfigKey.values();
    Assertions.assertEquals(all.size(), KEY_COUNT, "the registry read back a different number of keys than the docs count");
    return all;
  }

  /** connection.bufferSize -> ConnectionBufferSize */
  private static String pascal(String path) {
    StringBuilder out = new StringBuilder();
    for (String segment : path.split("\\.")) {
      out.append(Character.toUpperCase(segment.charAt(0))).append(segment.substring(1));
    }
    return out.toString();
  }

  private static ConfigKey byPath(String path) {
    for (ConfigKey key : ConfigKey.values()) {
      if (key.path.equals(path)) {
        return key;
      }
    }
    throw new IllegalArgumentException("no config key " + path);
  }

  /** the table has to be worth reading before it can be worth trusting */
  @Test
  public void everyKeyIsDescribedInAWholeSentence() {
    for (ConfigKey key : table()) {
      Assertions.assertFalse(key.description.isBlank(), key.fullName() + " has no meaning line");
      Assertions.assertTrue(key.description.contains(" "), key.fullName() + " is described by a word, not a sentence");
      Assertions.assertFalse(key.defaultValue.isBlank(), key.fullName() + " has no default");
    }
  }

  @Test
  public void keysAreDotLayeredCamelCase() {
    for (ConfigKey key : table()) {
      Assertions.assertTrue(DOT_LAYERED_CAMEL.matcher(key.path).matches(),
          key.fullName() + " must be <domain>.<leaf>, lowerCamelCase, no separators");
      Assertions.assertFalse(key.path.contains("_"), key.fullName() + " must not use snake_case");
    }
  }

  /**
   * the prefix is the library's root package without its reverse-DNS head, so the namespace an
   * operator types into a properties file is the one a developer imports. Read from the package the
   * registry actually lives in instead of a literal: a move that leaves the keys behind is the drift
   * every other guard in this file exists to make impossible.
   */
  @Test
  public void thePrefixIsThePackageWithoutItsReverseDnsHead() {
    String apiPackage = ConfigKey.class.getPackageName();
    Assertions.assertTrue(apiPackage.endsWith(".api"), apiPackage + " must stay the exported api package");
    String root = apiPackage.substring(0, apiPackage.length() - ".api".length());
    Assertions.assertTrue(root.startsWith("com."), root + " must stay reverse-DNS rooted");
    Assertions.assertEquals(root.substring("com.".length()), ConfigKey.PREFIX,
        "the property prefix has to move with the package");
  }

  /**
   * the pairing that makes the naming scheme load-bearing: hand every key a value from the wrong
   * family and its own validator has to refuse it. A {@code Size} key that accepts {@code 5s} is a
   * key whose suffix is decoration.
   */
  @Test
  public void aLeafSuffixSelectsItsValidator() {
    for (ConfigKey key : table()) {
      String probe = wrongFamily(key.kind);
      if (probe == null) {
        continue;
      }
      Properties props = new Properties();
      props.setProperty(key.fullName(), probe);
      List<String> bad = new ArrayList<>();
      key.read(props, bad);
      Assertions.assertFalse(bad.isEmpty(), key.fullName() + " accepted " + probe);
      Assertions.assertTrue(bad.getFirst().contains(familyRefusal(key.kind)),
          key.fullName() + " refused " + probe + " for the wrong reason: " + bad.getFirst());
    }
  }

  private static String wrongFamily(ConfigKey.Kind kind) {
    switch (kind) {
      case SIZE:
        return "5s";
      case TIMEOUT, INTERVAL, DURATION:
        return "5mb";
      case COUNT:
        return "5kb";
      default:
        return null;
    }
  }

  private static String familyRefusal(ConfigKey.Kind kind) {
    switch (kind) {
      case SIZE:
        return "carries a time unit";
      case TIMEOUT, INTERVAL, DURATION:
        return "carries a size unit";
      default:
        return "carries no unit";
    }
  }

  /** an enable switch is positive-form: reading it has to answer the same question every one asks */
  @Test
  public void anEnableSwitchIsAlwaysPositiveForm() {
    for (ConfigKey key : table()) {
      if (key.kind != ConfigKey.Kind.SWITCH) {
        continue;
      }
      Assertions.assertTrue(key.path.toLowerCase(Locale.ROOT).endsWith("enabled"),
          key.fullName() + " must read as a question with a yes or no answer");
      String leaf = key.path.substring(key.path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
      Assertions.assertFalse(
          leaf.startsWith("no") || leaf.startsWith("not") || leaf.startsWith("disable") || leaf.startsWith("without"),
          key.fullName() + " negates its own meaning");
      Assertions.assertFalse(key.path.toLowerCase(Locale.ROOT).contains("disable"), key.fullName() + " is a double negative");
    }
  }

  /** the Java side follows the key, or a caller reads one rule in the name and another in the value */
  @Test
  public void anAccessorPerKeyFollowsTheCollapsedPath() {
    for (ConfigKey key : table()) {
      String getter = "get" + pascal(key.path);
      Assertions.assertNotNull(find(getter), getter + " is missing");
      try {
        Field field = ServerConfig.class.getDeclaredField(decapitalize(pascal(key.path)));
        Assertions.assertFalse(Modifier.isStatic(field.getModifiers()), field.getName() + " must be per-server state");
      } catch (NoSuchFieldException e) {
        throw new AssertionError(key.fullName() + " has no backing field", e);
      }
    }
  }

  /** a value that lands in an int needs a declared ceiling, or a large unit silently wraps */
  @Test
  public void anIntAccessorHasABoundedKey() {
    int checked = 0;
    for (ConfigKey key : table()) {
      Method getter = find("get" + pascal(key.path));
      if (getter == null) {
        continue; // missing accessors are reported by theConfigIsOnlyEverReadFromAServer
      }
      if (getter.getReturnType() != int.class) {
        continue;
      }
      checked++;
      Assertions.assertNotNull(key.max, key.fullName() + " is read as an int, so it must declare a ceiling");
      Assertions.assertTrue(key.max <= Integer.MAX_VALUE, key.fullName() + " allows a value an int cannot hold");
    }
    Assertions.assertTrue(checked >= 10, "only " + checked + " int accessors were reached");
  }

  /**
   * the process-wide view is gone, and this is the assertion that keeps it gone. a static per-key
   * accessor reads whichever server started first, so a per-server setting silently stops being
   * per-server; three shipped defects had a handler ask the JVM for a value its exchange already
   * carried. the only statics left are the four public entry points ({@code defaults}, {@code from},
   * {@code describe}, {@code schema}), which is exactly the set a caller can reach without holding a
   * server
   */
  @Test
  public void theConfigIsOnlyEverReadFromAServer() {
    Set<String> allowed = Set.of("defaults", "from", "describe", "schema");
    List<String> hits = new ArrayList<>();
    for (Method method : ServerConfig.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers())
          && !allowed.contains(method.getName())) {
        hits.add(method.getName());
      }
    }
    Assertions.assertEquals(hits, List.of(), "these read the JVM-wide snapshot instead of the server's own config");
    for (ConfigKey key : table()) {
      Assertions.assertNotNull(find("get" + pascal(key.path)), "get" + pascal(key.path) + " is the per-server accessor");
    }
  }

  /**
   * a gate is only guidance if the value it asks for exists: the refusal tells the operator to set
   * the switch to something concrete, so that spelling has to be a real value of a real key.
   */
  @Test
  public void everyGateNamesARegisteredSwitch() {
    int gated = 0;
    for (ConfigKey key : table()) {
      if (key.gatePath == null) {
        continue;
      }
      gated++;
      ConfigKey gate = byPath(key.gatePath);
      Assertions.assertTrue(gate.kind == ConfigKey.Kind.SWITCH || gate.kind == ConfigKey.Kind.POLICY,
          key.fullName() + " is gated by " + gate.path + ", which is not a switch");
      String gateOnValue = key.gateOnValue();
      Assertions.assertNotNull(gateOnValue, key.fullName() + " gate has no on value");
      Assertions.assertFalse(gateOnValue.equalsIgnoreCase(key.gateOffValue), key.fullName() + " gates on its off value");
      Properties props = new Properties();
      props.setProperty(gate.fullName(), gateOnValue);
      props.setProperty(key.fullName(), key.defaultValue);
      List<String> bad = new ArrayList<>();
      for (String violation : ServerConfig.from(props).violations()) {
        if (violation.contains("no effect while")) {
          bad.add(violation);
        }
      }
      Assertions.assertEquals(bad, List.of(), key.fullName() + " stayed dead behind " + gate.fullName());
    }
    Assertions.assertTrue(gated >= 5, "only " + gated + " keys declare a gate");
  }

  /**
   * this branch keeps no rename map: a stale spelling is refused and sent to the dictionary rather
   * than translated. an alias list is a second source of truth about a key's former spelling,
   * and it rots the first time a key moves
   */
  @Test
  public void noKeyKeepsAnEarlierSpelling() {
    for (Field field : ConfigKey.class.getFields()) {
      Assertions.assertFalse(field.getName().toLowerCase(Locale.ROOT).contains("legacy"),
          "the registry keeps superseded spellings in " + field.getName());
    }
  }

  /**
   * the documented spelling of "no ceiling" is -1, for every key, and it is the only one. the old
   * assertion asked whether a ceiling key happened not to default to zero, which every row passes by
   * construction: a near-tautology that could not fail. what the table does have to agree on is read
   * here through the public entry point, both ways - every ceiling role accepts -1, every role that
   * means an amount refuses it and says why, and no other negative is a second spelling of unlimited.
   * {@code ServerConfigHardeningTest.minusOneIsTheOnlyNegativeSpelling} covers the same rule against
   * the unit-bearing spellings; this one walks every numeric row in the table, both roles
   */
  @Test
  public void unlimitedIsMinusOne() {
    Assertions.assertEquals(ServerConfig.UNLIMITED, -1);
    int sentinelDefaults = 0;
    for (ConfigKey key : table()) {
      if (!key.kind.quantity() && key.kind != ConfigKey.Kind.COUNT) {
        continue;
      }
      Properties props = new Properties();
      props.setProperty(key.fullName(), "-1");
      List<String> unlimited = ServerConfig.from(props).violations();
      Assertions.assertEquals(unlimited.size(), key.role.allowsUnlimited() ? 0 : 1,
          key.fullName() + "=-1 on role " + key.role + ": " + unlimited);
      if (!key.role.allowsUnlimited()) {
        Assertions.assertTrue(unlimited.getFirst().contains("-1 is a ceiling"),
            key.fullName() + "=-1 is refused without saying why: " + unlimited.getFirst());
      }
      if (key.defaultValue.equals("-1")) {
        sentinelDefaults++;
      }
      // a sentinel nobody configured must not be re-spelled, or the dictionary and the code diverge
      props.setProperty(key.fullName(), "-2");
      Assertions.assertEquals(ServerConfig.from(props).violations().size(), 1,
          key.fullName() + "=-2 read as something other than a refusal");
    }
    Assertions.assertTrue(sentinelDefaults >= 1, "the table advertises -1 as a default no key ships");
  }

  /**
   * a range is only real on a row whose role makes the row's numbers mean something: {@code NONE} is
   * read as "this kind holds no numbers", so its checks return before the range does. a numeric key
   * shipped as {@code NONE}, or a switch shipped with a range, would carry bounds nobody enforces
   */
  @Test
  public void aRangeOnlySitsOnARowThatCanEnforceIt() {
    int ranged = 0;
    for (ConfigKey key : table()) {
      boolean numeric = key.kind.quantity() || key.kind == ConfigKey.Kind.COUNT;
      if (key.min != null || key.max != null) {
        ranged++;
        Assertions.assertTrue(numeric, key.fullName() + " declares a range, but " + key.kind + " values are not numbers");
      }
      Assertions.assertFalse(numeric && key.role == ConfigKey.Role.NONE,
          key.fullName() + " holds a number as Role.NONE, so its range and its sentinels are both ignored");
    }
    Assertions.assertTrue(ranged >= 20, "only " + ranged + " keys declare a bound worth enforcing");
  }

  /**
   * an error may only point at a switch the row actually declares, and only at the sentinel the row
   * actually allows. wording shared by every key would tell an operator to go turn
   * something off that does not exist for half the table
   */
  @Test
  public void aRefusalOnlyPointsAtSomethingTheRowHas() {
    for (ConfigKey key : table()) {
      if (!key.kind.quantity()) {
        continue;
      }
      for (String zero : new String[] {"0", "0" + key.kind.baseSymbol()}) {
        Properties props = new Properties();
        // the gate is opened first: a zero behind a switch left off reports the switch, and this
        // test is about what the key's own role says about zero
        if (key.gatePath != null) {
          props.setProperty(byPath(key.gatePath).fullName(), key.gateOnValue());
        }
        props.setProperty(key.fullName(), zero);
        List<String> bad = ServerConfig.from(props).violations();
        Assertions.assertEquals(bad.size(), key.role.allowsZero() ? 0 : 1, key.fullName() + "=" + zero + ": " + bad);
        for (String line : bad) {
          Assertions.assertFalse(line.contains("is how this is switched off") && key.gatePath == null,
              key.fullName() + "=" + zero + " blames a switch it does not have: " + line);
          Assertions.assertFalse(line.contains("-1 is the spelling") && !key.role.allowsUnlimited(),
              key.fullName() + "=" + zero + " offers a sentinel it does not take: " + line);
        }
      }
    }
  }

  /** a default that its own key would refuse makes the table contradict itself, in every reader at once */
  @Test
  public void everyDefaultIsAValueTheKeyAccepts() {
    for (ConfigKey key : table()) {
      Properties props = new Properties();
      props.setProperty(key.fullName(), key.defaultValue);
      for (String line : ServerConfig.from(props).violations()) {
        Assertions.assertTrue(line.contains("has no effect"), key.fullName() + " refuses its own default: " + line);
        Assertions.assertNotNull(key.gatePath, key.fullName() + " is only refused because of a gate it does not have");
      }
    }
  }

  /** a bound an operator is shown has to be readable as the same kind of value they are writing */
  @Test
  public void aShownBoundCarriesItsUnit() {
    for (ConfigKey key : table()) {
      if (!key.kind.quantity()) {
        continue;
      }
      for (String bound : key.rangeText().split(", ")) {
        if (bound.chars().noneMatch(Character::isDigit) || bound.startsWith("-1") || key.kind == ConfigKey.Kind.COUNT) {
          continue;
        }
        Assertions.assertTrue(hasDigitFollowedByUnit(bound), key.fullName() + " shows a unit-less bound: " + bound);
      }
    }
  }

  private static boolean hasDigitFollowedByUnit(String s) {
    for (int i = 1; i < s.length(); i++) {
      if (Character.isDigit(s.charAt(i - 1)) && Character.isLowerCase(s.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  /**
   * every source in the shipped tree. a missing {@code src/main/java} is a broken run, not a passing
   * one: both walks below guard a rule that has already been broken in this repo's history, and a
   * silent skip is how such a guard goes quiet without anyone noticing
   */
  private static List<Path> mainSources() throws Exception {
    Path root = Path.of("src/main/java");
    Assertions.assertTrue(Files.isDirectory(root), "the source walk cannot run: " + root.toAbsolutePath()
        + " is not a directory (surefire must run from the project root)");
    try (Stream<Path> files = Files.walk(root)) {
      return files.filter(path -> path.toString().endsWith(".java")).toList();
    }
  }

  /**
   * a {@code @link} into {@link ServerConfig} naming a config path is a link to nothing. the packages
   * that carry these comments are not exported, so javadoc skips them and doclint never sees the
   * mistake; this walk is the only thing that does
   */
  @Test
  public void aServerConfigLinkNamesAMemberNotAPath() throws Exception {
    Pattern pathShaped = Pattern.compile("\\{@link ServerConfig#[a-z0-9]+\\.[A-Za-z]+\\(");
    List<String> hits = new ArrayList<>();
    for (Path source : mainSources()) {
      for (String line : Files.readAllLines(source)) {
        if (pathShaped.matcher(line).find()) {
          hits.add(source + ": " + line.trim());
        }
      }
    }
    Assertions.assertEquals(hits, List.of(), "these link to a key path, not to an accessor");
  }

  /**
   * a config value is read from a {@link ServerConfig} instance, never from the process-wide
   * snapshot. the accessors below {@code defaults()} exist for callers that genuinely have no
   * server to ask, and every one of them was once a bug: a ProxyHandler that capped an upstream
   * reply by whichever server started first, a AbstractWebSocket drain pool picked the same way, a frame
   * parser whose optional overload quietly used the global frame size. this walk is what keeps a
   * fourth one from being written.
   */
  @Test
  public void noMainCodeReadsTheProcessWideAccessors() throws Exception {
    Pattern accessorCall = Pattern.compile("ServerConfig\\.[a-z][A-Za-z0-9]*\\(");
    List<String> allowed =
        List.of("ServerConfig.defaults(", "ServerConfig.from(", "ServerConfig.describe(", "ServerConfig.schema(");
    List<String> hits = new ArrayList<>();
    for (Path source : mainSources()) {
      // the snapshot lives here: its own static accessors are the thing everyone else is barred from calling
      if (source.endsWith(Path.of("api", "ServerConfig.java"))) {
        continue;
      }
      for (String line : Files.readAllLines(source)) {
        if (accessorCall.matcher(line).find() && allowed.stream().noneMatch(line::contains)) {
          hits.add(source + ": " + line.trim());
        }
      }
    }
    Assertions.assertEquals(hits, List.of(), "these read the JVM-wide snapshot instead of the server's own config");
  }

  /**
   * "-0" is a bare number that is neither a magnitude nor a sentinel. The refusal for a unit-less
   * value ends by naming the bare sentinels, which reads as though -0 were one character from legal,
   * so a negative that is not the unlimited sentinel has to be refused for being negative.
   */
  @Test
  public void aNegativeIsRefusedForBeingNegative() {
    int checked = 0;
    for (ConfigKey key : table()) {
      if (!key.kind.quantity()) {
        continue;
      }
      Properties props = new Properties();
      if (key.gatePath != null) {
        props.setProperty(byPath(key.gatePath).fullName(), key.gateOnValue());
      }
      props.setProperty(key.fullName(), "-0");
      List<String> bad = ServerConfig.from(props).violations().stream().filter(line -> line.contains(key.path)).toList();
      Assertions.assertEquals(bad.size(), 1, key.fullName() + "=-0: " + bad);
      Assertions.assertFalse(bad.getFirst().contains("written bare"),
          key.fullName() + "=-0 was told to write a bare sentinel: " + bad.getFirst());
      checked++;
    }
    Assertions.assertTrue(checked >= 10, "only " + checked + " unit-bearing keys reached the negative probe");
  }

  /**
   * the editor metadata is a second rendering of the same table, and an indexer resolves
   * {@code "type"} as a class: a parenthetical there is not a comment on the type, it is a type that
   * matches nothing and the entry autocompletes as plain text. the unit grammar has to sit in the
   * description, which is the field the hover actually shows.
   */
  @Test
  public void editorMetadataTypesResolveAndUnitBearingRowsSayTheirUnits() {
    List<String> lines = ServerConfig.schema().lines().filter(line -> line.contains("\"name\": \"")).toList();
    Assertions.assertEquals(lines.size(), ConfigKey.values().size(), "the metadata lost a row");
    for (ConfigKey key : table()) {
      String line = lines.stream().filter(each -> each.contains(key.fullName())).findFirst()
          .orElseThrow(() -> new AssertionError(key.fullName() + " is missing from the editor metadata"));
      String type = field(line, "type");
      Assertions.assertTrue(type.equals("java.lang.String") || type.equals("java.lang.Boolean"),
          key.fullName() + " declares an editor type that resolves to no class: " + type);
      if (key.kind.quantity()) {
        Assertions.assertTrue(field(line, "description").contains(key.kind.units()),
            key.fullName() + " is a magnitude but its hover text never says which units");
      }
    }
  }

  /**
   * the metadata's defaultValue and description are the registry's own, not a second copy: the
   * default has to match verbatim, the description has to start from the meaning line, and the
   * trap warning / gate requirement an operator would otherwise only see in a refusal has to make
   * it into the hover text too.
   */
  @Test
  public void editorMetadataCarriesTheRegistryDefaultsDescriptionsAndNotes() {
    List<String> lines = ServerConfig.schema().lines().filter(line -> line.contains("\"name\": \"")).toList();
    for (ConfigKey key : table()) {
      String line = lines.stream().filter(each -> each.contains(key.fullName())).findFirst()
          .orElseThrow(() -> new AssertionError(key.fullName() + " is missing from the editor metadata"));
      Assertions.assertEquals(field(line, "defaultValue"), key.defaultValue,
          key.fullName() + " metadata default drifted from the registry");
      String description = field(line, "description");
      Assertions.assertTrue(description.contains(key.description),
          key.fullName() + " metadata description lost its meaning: " + description);
      if (key.note != null) {
        Assertions.assertTrue(description.contains(key.note),
            key.fullName() + " metadata description lost its note: " + description);
      }
      if (key.gatePath != null) {
        String gateOnValue = key.gateOnValue();
        Assertions.assertNotNull(gateOnValue, key.fullName() + " gate has no on value");
        Assertions.assertTrue(description.contains(key.gatePath) && description.contains(gateOnValue),
            key.fullName() + " metadata description lost its gate requirement: " + description);
      }
      if (key.kind == ConfigKey.Kind.POLICY) {
        for (String choice : key.allowedValues()) {
          Assertions.assertTrue(line.contains("\"" + choice + "\""), key.fullName() + " metadata enum is missing " + choice);
        }
      }
    }
  }

  /**
   * README's parameter table is the dictionary an operator reads before they reach
   * {@code ServerConfig.describe()}, so it is checked against the registry: one row per key, no row for a
   * key that does not exist, the type column naming the row's Kind, and the default column carrying the
   * registry's own default. A renamed or added key fails the build here instead of shipping a stale table.
   */
  @Test
  public void theDocumentedTableMatchesTheRegistry() throws Exception {
    Path readme = Path.of("README.md");
    Assertions.assertTrue(Files.isReadable(readme), "the dictionary guard cannot run: " + readme.toAbsolutePath()
        + " is not readable (surefire must run from the project root)");
    Pattern row =
        Pattern.compile("^\\| `" + Pattern.quote(ConfigKey.PREFIX + ".") + "([a-zA-Z0-9.]+)` \\| ([A-Za-z]+) \\| (.*) \\|");
    Map<String, String[]> documented = new LinkedHashMap<>();
    for (String line : Files.readAllLines(readme)) {
      Matcher matcher = row.matcher(line);
      if (!matcher.find()) {
        continue;
      }
      Assertions.assertNull(documented.put(matcher.group(1), new String[] {matcher.group(2), matcher.group(3)}),
          matcher.group(1) + " has two table rows");
    }
    List<String> undocumented = new ArrayList<>();
    for (ConfigKey key : table()) {
      String[] cells = documented.remove(key.path);
      if (cells == null) {
        undocumented.add(key.fullName());
        continue;
      }
      String label = switch (key.kind) {
        case SWITCH -> "boolean";
        case POLICY -> "policy";
        case LIST -> "list";
        default -> key.kind.suffix();
      };
      Assertions.assertEquals(cells[0], label, key.path + " column type must be its kind, not " + cells[0]);
      Assertions.assertTrue(cells[1].contains("`" + key.defaultValue + "`"),
          key.path + " documents default " + cells[1] + " but the registry says " + key.defaultValue);
    }
    Assertions.assertEquals(undocumented, List.of(), "these registered keys have no README row");
    Assertions.assertEquals(documented.keySet(), Set.of(), "README rows name keys the registry does not have");
  }

  /**
   * The two groups the doc enumerates by name - keys that read {@code -1} as "no ceiling", keys where
   * {@code 0} is itself the setting - are membership lists of {@link ConfigKey.Role#LIMIT} and
   * {@link ConfigKey.Role#ZERO_OK}, so they are a rendering of the registry rather than a second copy
   * of it. Retyping a key's role means moving it in the same commit as README.md.
   */
  @Test
  public void theDocumentedRoleGroupsMatchTheirRole() throws Exception {
    Map<ConfigKey.Role, String> chinese =
        Map.of(ConfigKey.Role.LIMIT, "有“不限”选项的键（([^）]*)）", ConfigKey.Role.ZERO_OK, "`0` 本身有意义的键（([^）]*)）");
    Map<String, Map<ConfigKey.Role, String>> documents = new LinkedHashMap<>();
    documents.put("README.md", chinese);
    Pattern keyToken = Pattern.compile("`([a-zA-Z][a-zA-Z0-9.]+)`");
    for (Map.Entry<String, Map<ConfigKey.Role, String>> document : documents.entrySet()) {
      String name = document.getKey();
      Path file = Path.of(name);
      Assertions.assertTrue(Files.isReadable(file), name + " is not readable, so its role groups went unguarded");
      String text = String.join("\n", Files.readAllLines(file));
      for (Map.Entry<ConfigKey.Role, String> group : document.getValue().entrySet()) {
        Matcher bullets = Pattern.compile(group.getValue()).matcher(text);
        Assertions.assertTrue(bullets.find(), name + " no longer lists its " + group.getKey() + " keys");
        Set<String> listed = new LinkedHashSet<>();
        Matcher token = keyToken.matcher(bullets.group(1));
        while (token.find()) {
          Assertions.assertTrue(listed.add(token.group(1)), name + " names " + token.group(1) + " twice");
        }
        Set<String> registered = new LinkedHashSet<>();
        for (ConfigKey key : table()) {
          if (key.role == group.getKey()) {
            registered.add(key.path);
          }
        }
        Assertions.assertEquals(listed, registered, name + " drifted from the " + group.getKey() + " role");
      }
    }
  }

  private static String field(String jsonLine, String name) {
    Matcher matcher = Pattern.compile("\"" + name + "\": \"([^\"]*)\"").matcher(jsonLine);
    Assertions.assertTrue(matcher.find(), "no " + name + " field in " + jsonLine);
    return matcher.group(1);
  }

  private static String decapitalize(String name) {
    return Character.toLowerCase(name.charAt(0)) + name.substring(1);
  }

  private static Method find(String name) {
    for (Method method : ServerConfig.class.getDeclaredMethods()) {
      if (method.getName().equals(name) && method.getParameterCount() == 0) {
        return method;
      }
    }
    return null;
  }

}
