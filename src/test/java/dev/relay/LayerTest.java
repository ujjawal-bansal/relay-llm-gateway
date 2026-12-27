package dev.relay;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.Utf8Entry;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Check compiled dependencies, including nested classes, method signatures and annotations. */
class LayerTest {
  private static final Map<String, Set<String>> ALLOWED =
      Map.of(
          "controller", Set.of("controller", "service", "model", "config"),
          "service", Set.of("service", "repository", "model", "config"),
          "repository", Set.of("repository", "model", "config"),
          "config", Set.of("config", "model"),
          "model", Set.of("model"));
  private static final Pattern RELAY_TYPE = Pattern.compile("dev/relay/(\\w+)/");
  private static final Pattern STORAGE =
      Pattern.compile("org/springframework/jdbc/|java/sql/|redis/clients/|com/zaxxer/hikari/");
  private static final Pattern WEB = Pattern.compile("org/springframework/web/|jakarta/servlet/");

  @Test
  void dependenciesPointInwardAndAdaptersOwnTheirFrameworks() throws Exception {
    var root = Path.of(Relay.class.getResource("Relay.class").toURI()).getParent();
    var checked = new HashSet<String>();
    try (var files = Files.walk(root)) {
      for (Path file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
        Path relative = root.relativize(file);
        if (relative.equals(Path.of("Relay.class"))) continue;
        String layer = relative.getName(0).toString();
        assertTrue(ALLOWED.containsKey(layer), () -> "Unclassified class " + relative);
        checked.add(layer);
        for (var constant : ClassFile.of().parse(file).constantPool()) {
          if (!(constant instanceof Utf8Entry value)) continue;
          String text = value.stringValue();
          var target = RELAY_TYPE.matcher(text);
          while (target.find()) {
            assertTrue(
                ALLOWED.get(layer).contains(target.group(1)),
                () -> relative + " references " + text);
          }
          if (STORAGE.matcher(text).find())
            assertEquals("repository", layer, relative + " uses persistence directly");
          if (WEB.matcher(text).find())
            assertEquals("controller", layer, relative + " uses the web framework directly");
        }
      }
    }
    assertEquals(ALLOWED.keySet(), checked);
  }
}
