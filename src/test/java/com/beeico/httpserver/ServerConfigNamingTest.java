package com.beeico.httpserver;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ConfigKey;
import com.beeico.httpserver.api.ServerConfig;

/**
 * A key's suffix is the validator, not a comment on it: {@code Size} promises the value carries
 * bytes, {@code Count} promises it carries nothing, {@code Enabled} promises a boolean. The unit
 * moved out of the name and into the value, so a name that still spells one - {@code ...Millis},
 * {@code ...Mb} - is a key that claims a rule it does not enforce.
 * <p>Every assertion here walks {@link ConfigKey#values()} rather than a list copied into this
 * file, so a setting is guarded the moment it is declared, and one that does not fit the grammar
 * fails rather than widening the exception.
 */
public class ServerConfigNamingTest {

  /** the unit belongs in the value; a name that repeats it is a name that can disagree with it */
  private static final Pattern UNIT_IN_A_NAME = Pattern.compile("(?i).*(millis|second|minute|hour|day|byte|kb|mb|gb).*");

  /** a domain then one leaf: the layering stops before it becomes a path nobody types correctly */
  private static final Pattern DOT_LAYERED_CAMEL = Pattern.compile("[a-z][A-Za-z0-9]*(\\.[a-z][A-Za-z0-9]*)?");

  /** the process-wide view, which is an accessor by another name */
  private static final Set<String> STATIC_NON_ACCESSORS = Set.of("describe", "schema", "defaults");

  private static List<ConfigKey> table() {
    List<ConfigKey> all = ConfigKey.values();
    Assert.assertTrue(all.size() >= 40, "the registry read back " + all.size() + " keys");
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
      Assert.assertFalse(key.description.isBlank(), key.fullName() + " has no meaning line");
      Assert.assertTrue(key.description.contains(" "), key.fullName() + " is described by a word, not a sentence");
      Assert.assertFalse(key.defaultValue.isBlank(), key.fullName() + " has no default");
    }
  }

  /** the leaf suffix and the declared kind are one decision written twice, so they cannot drift */
  @Test
  public void aLeafEndsWithTheSuffixItsKindPromises() {
    for (ConfigKey key : table()) {
      String leaf = key.path.substring(key.path.lastIndexOf('.') + 1);
      if (key.kind == ConfigKey.Kind.LIST) {
        Assert.assertEquals(leaf, "allowedOrigins", "a list is the one kind a fixed suffix cannot describe");
        continue;
      }
      Assert.assertTrue(leaf.toLowerCase(Locale.ROOT).endsWith(key.kind.suffix().toLowerCase(Locale.ROOT)),
          key.fullName() + " must end in " + key.kind.suffix());
    }
  }

  /** the counter-rule: a name that still carries a unit is a name that promises a unit the value lacks */
  @Test
  public void noKeyNameSpellsItsUnit() {
    for (ConfigKey key : table()) {
      Assert.assertFalse(UNIT_IN_A_NAME.matcher(key.path).matches(),
          key.fullName() + " carries a unit in its name; the value carries the unit");
    }
  }

  @Test
  public void keysAreDotLayeredCamelCase() {
    for (ConfigKey key : table()) {
      Assert.assertTrue(DOT_LAYERED_CAMEL.matcher(key.path).matches(),
          key.fullName() + " must be <domain>.<leaf> or a bare leaf, lowerCamelCase, no separators");
      Assert.assertFalse(key.path.contains("_"), key.fullName() + " must not use snake_case");
    }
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
      Assert.assertFalse(bad.isEmpty(), key.fullName() + " accepted " + probe);
      Assert.assertTrue(bad.get(0).contains(familyRefusal(key.kind)),
          key.fullName() + " refused " + probe + " for the wrong reason: " + bad.get(0));
    }
  }

  private static String wrongFamily(ConfigKey.Kind kind) {
    switch (kind) {
      case SIZE:
        return "5s";
      case TIMEOUT:
      case INTERVAL:
      case DURATION:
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
      case TIMEOUT:
      case INTERVAL:
      case DURATION:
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
      Assert.assertTrue(key.path.toLowerCase(Locale.ROOT).endsWith("enabled"),
          key.fullName() + " must read as a question with a yes or no answer");
      String leaf = key.path.substring(key.path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
      Assert.assertFalse(
          leaf.startsWith("no") || leaf.startsWith("not") || leaf.startsWith("disable") || leaf.startsWith("without"),
          key.fullName() + " negates its own meaning");
      Assert.assertFalse(key.path.toLowerCase(Locale.ROOT).contains("disable"), key.fullName() + " is a double negative");
    }
  }

  /** the Java side follows the key, or a caller reads one rule in the name and another in the value */
  @Test
  public void anAccessorPerKeyFollowsTheCollapsedPath() {
    for (ConfigKey key : table()) {
      String getter = "get" + pascal(key.path);
      Assert.assertTrue(find(getter) != null, getter + " is missing");
      try {
        Field field = ServerConfig.class.getDeclaredField(decapitalize(pascal(key.path)));
        Assert.assertFalse(Modifier.isStatic(field.getModifiers()), field.getName() + " must be per-server state");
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
      if (getter.getReturnType() != int.class) {
        continue;
      }
      checked++;
      Assert.assertNotNull(key.max, key.fullName() + " is read as an int, so it must declare a ceiling");
      Assert.assertTrue(key.max <= Integer.MAX_VALUE, key.fullName() + " allows a value an int cannot hold");
    }
    Assert.assertTrue(checked >= 10, "only " + checked + " int accessors were reached");
  }

  /** the static view is spelled from the same table, so it cannot keep a name the key dropped */
  @Test
  public void staticAccessorsSpellRegisteredPaths() {
    Set<String> paths = new HashSet<>();
    for (ConfigKey key : table()) {
      paths.add(decapitalize(pascal(key.path)));
    }
    int accessors = 0;
    for (Method method : ServerConfig.class.getDeclaredMethods()) {
      if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
          || method.getParameterCount() > 0 || STATIC_NON_ACCESSORS.contains(method.getName())) {
        continue;
      }
      Assert.assertTrue(paths.contains(method.getName()),
          "ServerConfig." + method.getName() + "() matches no registered key path");
      accessors++;
    }
    Assert.assertTrue(accessors >= 20, "only " + accessors + " static accessors were checked");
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
      Assert.assertTrue(gate.kind == ConfigKey.Kind.SWITCH || gate.kind == ConfigKey.Kind.POLICY,
          key.fullName() + " is gated by " + gate.path + ", which is not a switch");
      Assert.assertFalse(key.gateOnValue().equalsIgnoreCase(key.gateOffValue), key.fullName() + " gates on its off value");
      Properties props = new Properties();
      props.setProperty(gate.fullName(), key.gateOnValue());
      props.setProperty(key.fullName(), key.defaultValue);
      List<String> bad = new ArrayList<>();
      for (String violation : ServerConfig.from(props).violations()) {
        if (violation.contains("no effect while")) {
          bad.add(violation);
        }
      }
      Assert.assertEquals(bad, List.of(), key.fullName() + " stayed dead behind " + gate.fullName());
    }
    Assert.assertTrue(gated >= 5, "only " + gated + " keys declare a gate");
  }

  /** legacy names are the rename map, and an ambiguous one would make the refusal a guess */
  @Test
  public void aLegacyNameBelongsToExactlyOneKey() {
    Set<String> current = new HashSet<>();
    for (ConfigKey key : table()) {
      current.add(key.path);
    }
    Set<String> seen = new HashSet<>();
    for (ConfigKey key : table()) {
      for (String legacy : key.legacy) {
        Assert.assertFalse(legacy.contains("."), legacy + " predates the dot layering: keep the old flat spelling");
        Assert.assertFalse(current.contains(legacy), legacy + " is both a current key and a rename of " + key.path);
        Assert.assertTrue(seen.add(legacy), legacy + " is claimed by more than one key");
        Assert.assertFalse(legacy.equals(key.path), key.path + " lists itself as a legacy name");
      }
    }
    Assert.assertTrue(seen.size() >= 40, "only " + seen.size() + " legacy names are mapped");
  }

  /** the documented spelling of "no ceiling", which no numeric key may spell any other way */
  @Test
  public void unlimitedIsMinusOne() {
    Assert.assertEquals(ServerConfig.UNLIMITED, -1);
    for (ConfigKey key : table()) {
      if (key.role.allowsUnlimited()) {
        Assert.assertTrue(key.defaultValue.startsWith("-1") || !key.defaultValue.equals("0"),
            key.fullName() + " defaults to a ceiling nobody asked for");
      }
    }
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
