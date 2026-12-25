import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.beeico.bixi.api.ConfigKey;
import com.beeico.bixi.api.ServerConfig;

/**
 * Build tool, not shipped code: the {@code config-editor-metadata} execution runs this at
 * {@code process-classes} through the JDK's single-file source mode
 * ({@code java -cp target/classes ConfigurationMetadataGenerator.java <output>}), so {@code src/generator} is
 * no source root and the tool never becomes a class in the jar or a public {@code main} in the
 * exported API.
 * <p>
 * What it writes is {@link ServerConfig#schema()}: the {@code ConfigKey} table in the one path IDEA
 * and VS Code index without being configured to, which is what autocompletes a key, its unit-bearing
 * default and a policy's closed set of choices while they are being typed. No Spring dependency is
 * involved; the path is just a convention some indexers read. It is a build output rather than a
 * checked-in resource because a copy in version control is a second statement of the table - the
 * moment a key is renamed it would offer a setting the parser refuses.
 * <p>
 * It also refuses to write a table that is not the table: an empty registry, a key missing from the
 * output, a row without a default or description, or a policy with no choices fails the build here
 * instead of shipping an editor that suggests nothing or shows stale hover text.
 */
public class ConfigurationMetadataGenerator {

  public static void main(String[] args) throws Exception {
    String json = ServerConfig.schema();
    int keys = ConfigKey.values().size();
    if (keys == 0 || !json.startsWith("{")) {
      throw new IllegalStateException("schema() rendered " + keys + " keys and no JSON object");
    }
    if (json.lines().filter(line -> line.contains("\"name\": \"")).count() != keys) {
      throw new IllegalStateException("the metadata has one entry per registered key");
    }
    for (ConfigKey key : ConfigKey.values()) {
      String entry = "\"name\": \"" + key.fullName() + "\"";
      String line = json.lines().filter(candidate -> candidate.contains(entry)).findFirst()
          .orElseThrow(() -> new IllegalStateException(key.fullName() + " is missing from the metadata"));
      if (!line.contains("\"defaultValue\": \"" + key.defaultValue + "\"")) {
        throw new IllegalStateException(key.fullName() + " is missing its default " + key.defaultValue);
      }
      int descriptionAt = line.indexOf("\"description\": \"");
      int descriptionStart = descriptionAt + "\"description\": \"".length();
      if (descriptionAt < 0 || descriptionStart >= line.length() || line.charAt(descriptionStart) == '"') {
        throw new IllegalStateException(key.fullName() + " is missing its description");
      }
      if (key.kind == ConfigKey.Kind.POLICY && !line.contains("\"enum\": [")) {
        throw new IllegalStateException(key.fullName() + " is a policy and autocompletes nothing without its choices");
      }
    }
    Path out = Path.of(args[0]);
    Files.createDirectories(out.getParent());
    Files.writeString(out, json, StandardCharsets.UTF_8);
    if (!Files.readString(out, StandardCharsets.UTF_8).equals(json)) {
      throw new IllegalStateException("the written metadata is not what schema() rendered: " + out);
    }
    System.out.println("wrote " + out + " (" + keys + " properties)");
  }

}
