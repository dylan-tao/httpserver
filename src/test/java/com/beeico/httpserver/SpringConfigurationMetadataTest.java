package com.beeico.httpserver;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ConfigKey;
import com.beeico.httpserver.api.ServerConfig;

/**
 * The key table ships inside the jar as {@code META-INF/spring-configuration-metadata.json}: the one
 * path IDEA and VS Code index on a classpath without being configured to, which is what makes
 * {@code com.beeico.httpserver.*} keys, their unit-bearing defaults and their policy choices
 * autocomplete in an application.properties file.
 * <p>
 * Nothing in the project depends on Spring - the file is a convention some indexers happen to read.
 * It is written here rather than checked in because a copy in version control is a second statement
 * of the table: the moment a key is renamed it would offer a setting the parser refuses, and the
 * only thing keeping {@link ServerConfig#schema()} honest would be this test.
 * <p>
 * The build runs this through a surefire execution bound to {@code process-test-classes} - after
 * compilation, before {@code maven-jar-plugin} packages {@code target/classes} - with
 * {@code skipTests=false}, so {@code -DskipTests} still produces the metadata and only
 * {@code -Dmaven.test.skip}, which never compiles this class, drops it.
 */
public class SpringConfigurationMetadataTest {

  private static final String RESOURCE = "META-INF/spring-configuration-metadata.json";

  /**
   * renders the metadata next to the compiled classes, where {@code maven-jar-plugin} picks it up,
   * and pins what was written to the table it came from
   */
  @Test
  public void theKeyTableIsPackagedAsEditorMetadata() throws Exception {
    Path out = mainClasses().resolve(RESOURCE);
    String json = ServerConfig.schema();
    Files.createDirectories(out.getParent());
    Files.writeString(out, json, StandardCharsets.UTF_8);
    Assert.assertEquals(Files.readString(out, StandardCharsets.UTF_8), json, "what is packaged is what schema() renders");
    Assert.assertEquals(json.lines().filter(line -> line.contains("\"name\": \"")).count(), ConfigKey.values().size(),
        "one entry per registered key");
    for (ConfigKey key : ConfigKey.values()) {
      Assert.assertTrue(json.contains("\"" + key.fullName() + "\""), key.fullName() + " is missing from the metadata");
    }
    Assert.assertTrue(json.contains("\"enum\": [\"ignore\", \"requireMatch\", \"requireMatchOrMissing\"]"),
        "a policy autocompletes its choices, not just its name");
  }

  /** the directory the main classes were loaded from, which is what gets jarred */
  private static Path mainClasses() throws Exception {
    CodeSource source = ServerConfig.class.getProtectionDomain().getCodeSource();
    Assert.assertNotNull(source, "ServerConfig was loaded without a code source");
    URL location = source.getLocation();
    Assert.assertEquals(location.getProtocol(), "file",
        "the main classes must be a directory to write metadata into, not " + location);
    Path classes = Path.of(location.toURI());
    Assert.assertTrue(Files.isRegularFile(classes.resolve("com/beeico/httpserver/api/ServerConfig.class")),
        classes + " is not the root the api package sits under");
    return classes;
  }

}
