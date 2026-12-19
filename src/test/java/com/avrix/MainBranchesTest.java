package com.avrix;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Branch-focused unit tests for {@link Main} reflection-safe behavior.
 * <p>
 * {@link Main#main(String[])} is intentionally never invoked because it starts the full game runtime.
 */
@DisplayName("Main Branch Tests")
class MainBranchesTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should prevent direct instantiation of the entrypoint class")
    void shouldPreventDirectInstantiation() throws Exception {
        Constructor<Main> constructor = Main.class.getDeclaredConstructor();
        constructor.setAccessible(true);

        assertThatThrownBy(constructor::newInstance)
                .hasCauseInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Should strip repeated loader flags while preserving game argument order")
    void shouldStripRepeatedLoaderFlagsAndPreserveOrder() throws Exception {
        Method filter = Main.class.getDeclaredMethod("filterLoaderArguments", String[].class);
        filter.setAccessible(true);

        String[] result = (String[]) filter.invoke(
                null,
                (Object) new String[]{
                        "-game",
                        "--strict",
                        "--debug",
                        "--no-redirect-log",
                        "--strict",
                        "-more"
                }
        );

        assertThat(result).containsExactly("-game", "--debug", "-more");
    }

    @Test
    @DisplayName("Should not initialize logging or run retention when Main is only loaded")
    void shouldNotTouchLogsWhenMainClassIsLoaded() throws Exception {
        Path logDirectory = Files.createDirectories(tempDir.resolve("logs"));
        Path oldLog = Files.writeString(logDirectory.resolve("avrix-2025-01-01_00-00-00-001.log"), "old");
        Files.setLastModifiedTime(oldLog, FileTime.from(Instant.now().minus(10, ChronoUnit.DAYS)));

        runProbe("main", logDirectory);

        try (var files = Files.list(logDirectory)) {
            List<String> names = files.map(path -> path.getFileName().toString()).toList();
            assertThat(names).containsExactly("avrix-2025-01-01_00-00-00-001.log");
        }
        assertThat(Files.readString(oldLog)).isEqualTo("old");
    }

    @Test
    @DisplayName("The logging sentinel must detect an explicitly initialized logger")
    void shouldCreateSentinelWhenLoggingIsInitialized() throws Exception {
        Path logDirectory = Files.createDirectories(tempDir.resolve("logs"));

        runProbe("logger", logDirectory);

        Path sentinel = logDirectory.resolve("initialized.log");
        assertThat(sentinel).isRegularFile();
        assertThat(Files.readString(sentinel)).isEqualTo("LOGGING_SENTINEL" + System.lineSeparator());
    }

    private Path loggingConfiguration() throws IOException {
        return Files.writeString(tempDir.resolve("logback-sentinel.xml"), """
                <configuration>
                    <appender name="SENTINEL" class="ch.qos.logback.core.FileAppender">
                        <file>${avrix.test.log.sentinel}</file>
                        <encoder>
                            <pattern>%msg%n</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="SENTINEL"/>
                    </root>
                </configuration>
                """);
    }

    private void runProbe(String mode, Path logDirectory) throws Exception {
        Path processOutput = tempDir.resolve(mode + "-probe.log");
        Process process = new ProcessBuilder(
                javaExecutable(),
                "-Davrix.log.dir=" + logDirectory,
                "-Davrix.test.log.sentinel=" + logDirectory.resolve("initialized.log"),
                "-Dlogback.configurationFile=" + loggingConfiguration().toUri(),
                "-cp",
                childClasspath(),
                MainAccessProbe.class.getName(),
                mode
        ).directory(tempDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(processOutput.toFile())
                .start();
        try {
            process.getOutputStream().close();
            assertThat(process.waitFor(30, TimeUnit.SECONDS))
                    .as("The %s probe should finish within 30 seconds", mode).isTrue();
            assertThat(process.exitValue())
                    .as("Probe output:%n%s", Files.readString(processOutput)).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(5, TimeUnit.SECONDS))
                        .as("The %s probe should terminate after cleanup", mode).isTrue();
            }
        }
    }

    private static String javaExecutable() {
        boolean windows = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT)
                .contains("win");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    private static String childClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        String classpath = System.getProperty("java.class.path");
        if (classpath != null) {
            entries.addAll(Arrays.asList(classpath.split(File.pathSeparator)));
        }

        ClassLoader loader = Main.class.getClassLoader();
        while (loader != null) {
            if (loader instanceof URLClassLoader urlClassLoader) {
                for (URL url : urlClassLoader.getURLs()) {
                    addCodeSource(entries, url);
                }
            }
            loader = loader.getParent();
        }

        addCodeSource(entries, Main.class);
        addCodeSource(entries, MainAccessProbe.class);
        return String.join(File.pathSeparator, entries);
    }

    private static void addCodeSource(Set<String> entries, Class<?> type) {
        var codeSource = type.getProtectionDomain().getCodeSource();
        if (codeSource != null) {
            addCodeSource(entries, codeSource.getLocation());
        }
    }

    private static void addCodeSource(Set<String> entries, URL url) {
        if (url == null || !"file".equalsIgnoreCase(url.getProtocol())) {
            return;
        }
        try {
            entries.add(Path.of(url.toURI()).toString());
        } catch (Exception ignored) {
            // A malformed classpath entry cannot be forwarded to the child JVM.
        }
    }

    /**
     * Loads {@link Main} or deliberately initializes logging in an isolated JVM.
     */
    public static final class MainAccessProbe {

        private MainAccessProbe() {
        }

        /**
         * Runs the class-loading check or the logging sentinel's positive control.
         *
         * @param args single mode selecting Main loading or explicit logger initialization
         * @throws ClassNotFoundException if Main cannot be loaded
         * @throws IllegalArgumentException if the probe mode is not recognized
         */
        public static void main(String[] args) throws ClassNotFoundException {
            switch (args[0]) {
                case "main" -> Class.forName(Main.class.getName(), true, Main.class.getClassLoader());
                case "logger" -> LoggerFactory.getLogger(MainAccessProbe.class).info("LOGGING_SENTINEL");
                default -> throw new IllegalArgumentException("Unknown probe mode: " + args[0]);
            }
        }
    }
}
