package com.beeico.httpserver;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerConfig;

/**
 * The naming rule for a configuration key is the rule that keeps the rest of the table
 * readable: lowerCamelCase, and a key that measures something states its unit in its name, so
 * {@code bufferSize=10} is no longer a question about bytes or kilobytes and {@code 0} is never
 * a spelling of "off" - {@code -1} is, and an enable switch is a boolean.
 * <p>The rule is checked against the source of {@link ServerConfig}, not against a list copied
 * here, so a key is covered the moment it is parsed. There is no legacy whitelist: 5.0 renamed
 * everything and kept nothing.
 */
public class ServerConfigNamingTest {

  /** the units a key may carry, finest to coarsest, plus the counting and ratio suffixes */
  private static final Pattern UNIT_SUFFIX =
      Pattern.compile(".*(Millis|Seconds|Minutes|Hours|Days|Bytes|Kb|Mb|Gb|Count|Percent|BasisPoints)$");

  /** underscores are matched on purpose: a snake_case key has to be seen to be rejected */
  private static final Pattern KEY = Pattern.compile("\"([A-Za-z][A-Za-z0-9_]*)\"");

  private static final Pattern QUALIFIED_KEY = Pattern.compile("PREFIX \\+ \"\\.([A-Za-z][A-Za-z0-9_]*)\"");

  private static final List<String> MEASURED = new ArrayList<>();

  private static final List<String> SWITCHES = new ArrayList<>();

  private static final List<String> LISTS = new ArrayList<>();

  private static final List<String> UNCLASSIFIED = new ArrayList<>();

  private static volatile boolean classified;

  /**
   * reads the keys out of the parse block. a key is named by the helper call that reads it, so
   * the classification needs the line, not just the literal
   */
  private static synchronized void classify() throws IOException {
    if (classified) {
      return;
    }
    Path source = null;
    for (Path candidate : List.of(Path.of("src/main/java/com/beeico/httpserver/api/ServerConfig.java"),
        Path.of("../src/main/java/com/beeico/httpserver/api/ServerConfig.java"))) {
      if (Files.isRegularFile(candidate)) {
        source = candidate;
        break;
      }
    }
    if (source == null) {
      throw new SkipException("ServerConfig.java is not reachable from " + Path.of("").toAbsolutePath());
    }
    String text = Files.readString(source);
    int start = text.indexOf("private ServerConfig(Properties props)");
    int end = text.indexOf("violations = List.copyOf");
    Assert.assertTrue(start >= 0 && end > start, "the parse block of ServerConfig was not found");
    for (String line : text.substring(start, end).split("\n")) {
      List<String> names = new ArrayList<>();
      for (Pattern pattern : List.of(KEY, QUALIFIED_KEY)) {
        Matcher matcher = pattern.matcher(line);
        while (matcher.find()) {
          names.add(matcher.group(1));
        }
      }
      for (String name : names) {
        if (line.contains("boolProp(")) {
          SWITCHES.add(name);
        } else if (line.contains("getProperty(")) {
          LISTS.add(name);
        } else if (line.contains("Prop(props") || line.contains("toInt(bad")) {
          MEASURED.add(name);
        } else {
          UNCLASSIFIED.add(name);
        }
      }
    }
    classified = true;
  }

  /** a broken extraction would make every other assertion here vacuously true */
  @Test
  public void everyParsedKeyIsCollected() throws IOException {
    classify();
    Assert.assertEquals(UNCLASSIFIED, List.of(), "literals in the parse block that are not keys");
    Assert.assertTrue(MEASURED.size() >= 30, "only " + MEASURED.size() + " measured keys were read: " + MEASURED);
    Assert.assertTrue(SWITCHES.size() >= 12, "only " + SWITCHES.size() + " boolean keys were read: " + SWITCHES);
    Assert.assertEquals(LISTS.size(), 1, "only the Origin allow-list is a list-valued key: " + LISTS);
  }

  @Test
  public void measuredKeysNameTheirUnit() throws IOException {
    classify();
    for (String key : MEASURED) {
      Assert.assertTrue(UNIT_SUFFIX.matcher(key).matches(),
          key + " must end in one of Millis|Seconds|Minutes|Hours|Days|Bytes|Kb|Mb|Gb|Count|Percent|BasisPoints");
      Assert.assertFalse(key.matches("(?i).*(size|amount)$"), key + " states no unit");
    }
  }

  /** an enable switch is a boolean, so it must not borrow a unit suffix from a measured key */
  @Test
  public void switchKeysCarryNoUnit() throws IOException {
    classify();
    for (String key : SWITCHES) {
      Assert.assertFalse(UNIT_SUFFIX.matcher(key).matches(), key + " is a boolean: it measures nothing");
    }
  }

  @Test
  public void keysAreCamelCaseWithoutSeparators() throws IOException {
    classify();
    List<String> all = new ArrayList<>();
    all.addAll(MEASURED);
    all.addAll(SWITCHES);
    all.addAll(LISTS);
    Assert.assertTrue(all.containsAll(SWITCHES), "classification dropped keys");
    for (String key : all) {
      Assert.assertFalse(key.contains("_"), key + " must be camelCase, not snake_case");
      Assert.assertTrue(key.matches("[a-z][A-Za-z0-9]*"), key + " must start lower case and stay camelCase");
    }
  }

  /** the Java side follows the same rule, or the getter undoes what the key promised */
  @Test
  public void measuredFieldsAndAccessorsNameTheirUnit() {
    for (Field field : ServerConfig.class.getDeclaredFields()) {
      Class<?> type = field.getType();
      if (Modifier.isStatic(field.getModifiers()) || type != int.class && type != long.class) {
        continue;
      }
      Assert.assertTrue(UNIT_SUFFIX.matcher(field.getName()).matches(),
          "field " + field.getName() + " must end in a unit suffix");
    }
    for (Method method : ServerConfig.class.getMethods()) {
      Class<?> type = method.getReturnType();
      if ((type == int.class || type == long.class) && !method.getName().equals("hashCode")) {
        Assert.assertFalse(method.getName().matches("(?i).*(size|amount)$"),
            "accessor " + method.getName() + " returns a bare count: name its unit");
      }
    }
  }

  /** the documented spelling of "no ceiling", which no numeric key may spell any other way */
  @Test
  public void unlimitedIsMinusOne() {
    Assert.assertEquals(ServerConfig.UNLIMITED, -1);
  }

}
