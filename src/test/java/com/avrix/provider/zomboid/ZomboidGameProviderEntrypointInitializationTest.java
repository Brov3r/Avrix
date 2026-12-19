package com.avrix.provider.zomboid;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the game entrypoint is initialized outside the provider launch monitor.
 */
@DisplayName("ZomboidGameProvider entrypoint initialization tests")
class ZomboidGameProviderEntrypointInitializationTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should not initialize the entrypoint while holding the launch monitor")
    void shouldInitializeEntrypointOutsideLaunchMonitor() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("game"));
        Files.createFile(gameRoot.resolve("ProjectZomboid64.exe"));

        ProcessBuilder builder = new ProcessBuilder(
                javaExecutable().toString(),
                "-Davrix.game.dir=" + gameRoot,
                "-Davrix.environment=client",
                "-Davrix.log.dir=" + tempDir.resolve("logs"),
                "-cp",
                childClasspath(),
                ChildMain.class.getName()
        );
        builder.directory(gameRoot.toFile());
        builder.redirectErrorStream(true);
        Path log = tempDir.resolve("child.log");
        builder.redirectOutput(log.toFile());
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
                "AVRIX_ENVIRONMENT", "AVRIX_GAME_DIR", "ZOMBOID_DIR"));
        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("child must complete the synthetic launch").isTrue();
            String output = Files.readString(log, StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(output).isZero();
            assertThat(output).contains("heldMonitor=false", "entrypointRan=true");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(5, TimeUnit.SECONDS))
                        .as("child must exit after forced termination").isTrue();
            }
            process.getOutputStream().close();
            process.getInputStream().close();
            process.getErrorStream().close();
        }
    }

    private static Path javaExecutable() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
    }

    private String childClasspath() throws Exception {
        var entries = new LinkedHashSet<String>();
        for (ClassLoader loader = getClass().getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        entries.add(Path.of(url.toURI()).toAbsolutePath().toString());
                    }
                }
            }
        }
        Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).toAbsolutePath().toString()).forEach(entries::add);
        return String.join(File.pathSeparator, entries);
    }

    /**
     * Child JVM that launches a synthetic entrypoint through the real provider.
     */
    public static final class ChildMain {
        private ChildMain() {
        }

        /**
         * Runs the synthetic launch.
         *
         * @param args unused process arguments
         * @throws Exception if provider setup fails
         */
        public static void main(String[] args) throws Exception {
            try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ChildMain.class.getClassLoader())) {
                ZomboidGameProvider provider = new ZomboidGameProvider() {
                    /**
                     * Selects the class-initialization monitor probe.
                     *
                     * @return synthetic entrypoint binary name
                     */
                    @Override
                    public String getEntrypoint() {
                        return MonitorProbeEntrypoint.class.getName();
                    }

                    /**
                     * Avoids reading installed game archives for this monitor-only fixture.
                     *
                     * @return synthetic normalized version
                     */
                    @Override
                    public String getNormalizedVersion() {
                        return "42.0.0";
                    }

                    /**
                     * Prevents fixture setup from depending on game libraries.
                     *
                     * @return an empty library list
                     */
                    @Override
                    public List<Path> getJavaLibsPath() {
                        return List.of();
                    }
                };
                ProbeState.provider = provider;
                try {
                    provider.init(loader);
                    provider.launch(new String[0]);
                    System.out.println("heldMonitor=" + ProbeState.heldMonitor);
                    System.out.println("entrypointRan=" + ProbeState.entrypointRan);
                } finally {
                    provider.close();
                }
            }
        }
    }

    /**
     * State shared between the synthetic entrypoint and its child process.
     */
    public static final class ProbeState {
        private static ZomboidGameProvider provider;
        private static boolean heldMonitor;
        private static boolean entrypointRan;

        private ProbeState() {
        }
    }

    /**
     * Synthetic entrypoint that records whether class initialization held the provider monitor.
     */
    public static final class MonitorProbeEntrypoint {
        static {
            ProbeState.heldMonitor = Thread.holdsLock(ProbeState.provider);
        }

        private MonitorProbeEntrypoint() {
        }

        /**
         * Marks that the entrypoint itself ran.
         *
         * @param args unused game arguments
         */
        public static void main(String[] args) {
            ProbeState.entrypointRan = true;
        }
    }
}
