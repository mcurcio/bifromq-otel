package io.github.mcurcio.bifromq.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * No class of the plugin does work when it is loaded: a failing static initialiser throws an
 * Error out of the broker's reflective construction, past its catch. A class has a static
 * initialiser exactly when its class file declares a {@code <clinit>} method; a static final field
 * holding a compile-time constant needs none.
 */
class NoStaticWorkTest {

  static List<Class<?>> pluginClasses() throws ClassNotFoundException {
    return List.of(
        BifromqOtelPlugin.class,
        OtelContext.class,
        ActivityListener.class,
        ActivityInstruments.class,
        MeterInstruments.class,
        InertInstruments.class,
        OtelSdk.class,
        MetricsPage.class,
        Class.forName(MetricsPage.class.getName() + "$Format"),
        Class.forName(MetricsPage.class.getName() + "$Answer"),
        PageExecutor.class,
        Class.forName(PageExecutor.class.getName() + "$Request"));
  }

  /**
   * Every class file the plugin's package compiles to, nested and synthetic ones included (an enum
   * switch compiles to one with a static initialiser), is listed in {@link #pluginClasses()} and has no initialiser.
   */
  @Test
  void noClassFileOfThePackageHasAStaticInitialiser() throws Exception {
    Path dir = Path.of(BifromqOtelPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI())
        .resolve(BifromqOtelPlugin.class.getPackageName().replace('.', '/'));
    List<Path> files;
    try (Stream<Path> listed = Files.list(dir)) {
      files = listed.filter(f -> f.toString().endsWith(".class")).sorted().collect(Collectors.toList());
    }
    Set<String> names = files.stream().map(f -> f.getFileName().toString()).collect(Collectors.toSet());
    Set<String> want = pluginClasses().stream().map(c -> c.getName().substring(c.getPackageName().length() + 1) + ".class").collect(Collectors.toSet());
    assertEquals(want, names, "the package compiles to exactly the listed classes");
    for (Path file : files) {
      String bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
      assertFalse(bytes.contains("<clinit>"), file.getFileName() + " has a static initialiser");
    }
  }

  @ParameterizedTest
  @MethodSource("pluginClasses")
  void everyStaticFieldIsAFinalStringOrPrimitive(Class<?> type) {
    for (Field field : type.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())) {
        assertTrue(Modifier.isFinal(field.getModifiers()), field + " is not final");
        assertTrue(
            field.getType().isPrimitive() || field.getType() == String.class,
            field + " is not a String or a primitive");
      }
    }
  }
}
