package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.loader.LoaderContext;
import com.avrix.loader.LoaderFactory;
import com.avrix.provider.zomboid.approval.ZomboidSwingApprovalFrontend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Covers startup properties and thread-local state in isolated JVMs without game binaries. */
class ZomboidGameProviderProcessRegressionTest {
    @TempDir
    private Path directory;

    private Path game;
    private Path other;

    @BeforeEach
    void createInstallation() throws Exception {
        game = Files.createDirectories(directory.resolve("game"));
        other = Files.createDirectories(directory.resolve("other"));
        Files.createFile(game.resolve("ProjectZomboid64.exe"));
        Files.writeString(game.resolve("media.txt"), "identical fixture");
        Files.writeString(other.resolve("media.txt"), "identical fixture");
    }

    @Test
    void shouldRejectAnOverriddenNioDirectoryThatDisguisesDifferentOsCwd() throws Exception {
        runChild(other, game, "validate", "rejected");
        assertNoProbeFiles();
    }

    @Test
    void shouldRejectDifferentNioCwdEvenWhenIoUsesTheGameRoot() throws Exception {
        runChild(game, other, "validate", "rejected");
        assertNoProbeFiles();
    }

    @Test
    void shouldAcceptMatchingIoAndNioDirectoriesAndRemoveTheProbe() throws Exception {
        runChild(game, game, "validate", "accepted");
        assertNoProbeFiles();
    }

    @Test
    void shouldNotMistakeALatePropertyChangeForAnOsDirectoryChange() throws Exception {
        runChild(game, game, "late-user-dir", "accepted");
        assertNoProbeFiles();
    }

    @Test
    void shouldAcceptReadOnlyRootWithoutChangingItsDirectoryEntries() throws Exception {
        Set<PosixFilePermission> permissions = makeReadOnly(game);
        FileTime modified = Files.getLastModifiedTime(game);
        try {
            runChild(game, game, "validate-three-times", "accepted");
            assertThat(Files.getLastModifiedTime(game)).isEqualTo(modified);
            assertNoProbeFiles();
        } finally {
            Files.setPosixFilePermissions(game, permissions);
        }
    }

    @Test
    void shouldRejectDisguisedCwdWithoutWritingWhenProcfsIsAvailable() throws Exception {
        assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")
                && Files.isDirectory(Path.of(File.separator, "proc", "self", "cwd")));
        Files.createFile(other.resolve("ProjectZomboid64.exe"));
        FileTime modified = Files.getLastModifiedTime(game);
        runChild(other, game, "validate", "rejected");
        assertThat(Files.getLastModifiedTime(game)).isEqualTo(modified);
        assertNoProbeFiles();
    }

    @Test
    void shouldFallBackToRelativeIoWhenAnOptionalProbeCannotBeWritten() throws Exception {
        Set<PosixFilePermission> permissions = makeReadOnly(game);
        try {
            String output = runChild(game, game, "fallback-three-times", "accepted");
            assertThat(output.lines().filter(line -> line.contains("Cannot create optional working-directory probe"))
                    .count()).isEqualTo(1);
            assertNoProbeFiles();
        } finally {
            Files.setPosixFilePermissions(game, permissions);
        }
    }

    @Test
    void shouldNotHideKnownRelativeIoMismatchInReadOnlyRoot() throws Exception {
        Set<PosixFilePermission> permissions = makeReadOnly(game);
        try {
            runChild(other, game, "fallback", "rejected");
            assertNoProbeFiles();
        } finally {
            Files.setPosixFilePermissions(game, permissions);
        }
    }

    @Test
    void shouldAllowFeaturelessReadOnlyFixturesWithAnExplicitUncertaintyWarning() throws Exception {
        Path empty = Files.createDirectories(directory.resolve("empty"));
        Set<PosixFilePermission> permissions = makeReadOnly(empty);
        try {
            runChild(empty, empty, "validate-three-times", "accepted", empty);
            String output = runChild(empty, empty, "fallback-three-times", "accepted", empty);
            assertThat(output).contains("Continuing after 0 relative IO file check(s)",
                    "matching samples do not prove directory identity");
            try (var files = Files.list(empty)) {
                assertThat(files.toList()).isEmpty();
            }
        } finally {
            Files.setPosixFilePermissions(empty, permissions);
        }
    }

    @Test
    void shouldRejectDisguisedCwdForAFeaturelessWritableRoot() throws Exception {
        Path empty = Files.createDirectories(directory.resolve("empty"));
        runChild(other, empty, "fallback", "rejected", empty);
        try (var files = Files.list(empty)) {
            assertThat(files.toList()).isEmpty();
        }
    }

    @Test
    void shouldNotRepeatAWritableProbeForAnUnchangedRoot() throws Exception {
        runChild(game, game, "fallback-three-times", "accepted");
        assertNoProbeFiles();
    }

    private Set<PosixFilePermission> makeReadOnly(Path root) throws Exception {
        assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "Deterministic readonly fixture requires POSIX permissions");
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(root);
        Files.setPosixFilePermissions(root, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        boolean writable = Files.isWritable(root);
        if (writable) {
            Files.setPosixFilePermissions(root, permissions);
        }
        assumeFalse(writable, "Privileged users can bypass readonly fixture permissions");
        return permissions;
    }

    @Test
    void shouldRestoreTheFactoryOwnersContextClassLoaderAfterClose() throws Exception {
        runChild(game, game, "factory-tccl", "accepted");
    }

    @Test
    void shouldKeepServerAwtHeadlessWithoutSuppressingTheOriginalGuiCandidate() throws Exception {
        runChild(game, game, "server-gui", "accepted");
    }

    @Test
    void shouldPreserveTheContextClassLoaderInstalledByTheEntrypoint() throws Exception {
        runChild(game, game, "launch-tccl", "accepted");
    }

    private void assertNoProbeFiles() throws Exception {
        try (var files = Files.list(game)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .noneMatch(name -> name.startsWith(".avrix-cwd-"));
        }
    }

    private String runChild(Path workingDirectory, Path nioDirectory, String mode, String expected) throws Exception {
        return runChild(workingDirectory, nioDirectory, mode, expected, game);
    }

    private String runChild(
            Path workingDirectory, Path nioDirectory, String mode, String expected, Path selectedGame
    ) throws Exception {
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")
                ? "java.exe" : "java";
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-Duser.dir=" + nioDirectory,
                "-Davrix.game.dir=" + selectedGame,
                "-Davrix.environment=client",
                "-Davrix.cachedir=" + directory.resolve("cache"),
                "-Davrix.log.dir=" + directory.resolve("logs"),
                "-Davrix.approval.frontend=none",
                "-Djava.awt.headless=false",
                "-cp", childClasspath(), ChildMain.class.getName(),
                mode, expected, other.toString()));
        Path output = directory.resolve(mode + ".log");
        ProcessBuilder builder = new ProcessBuilder(command).directory(workingDirectory.toFile())
                .redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
                "AVRIX_ENVIRONMENT", "AVRIX_GAME_DIR", "ZOMBOID_DIR"));
        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("Child JVM must terminate").isTrue();
            String text = Files.readString(output);
            assertThat(process.exitValue()).as(text).isZero();
            return text;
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

    private String childClasspath() throws Exception {
        Set<String> entries = new LinkedHashSet<>();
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
                .map(path -> Path.of(path).toAbsolutePath().toString()).forEach(entries::add);
        for (Class<?> type : List.of(getClass(), LoaderFactory.class)) {
            entries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        return String.join(File.pathSeparator, entries);
    }

    /** Child entrypoint for process-sensitive provider checks. */
    public static final class ChildMain {
        private ChildMain() {
        }

        /**
         * Runs one synthetic scenario and signals a violated contract with a nonzero process exit.
         *
         * @param args scenario name, expected validation outcome and alternate directory
         * @throws Exception if a fixture or a runtime contract fails
         * @throws IllegalArgumentException if the scenario name is unknown
         */
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "validate", "late-user-dir", "validate-three-times", "fallback", "fallback-three-times" -> {
                    if ("late-user-dir".equals(args[0])) {
                        Path.of("").toAbsolutePath();
                        System.setProperty("user.dir", args[2]);
                    }
                    boolean accepted;
                    ZomboidGameProvider provider = new ZomboidGameProvider();
                    try {
                        validate(provider, args[0]);
                        if (args[0].endsWith("three-times")) {
                            Path root = Path.of(System.getProperty("avrix.game.dir"));
                            FileTime modified = Files.getLastModifiedTime(root);
                            if ("fallback-three-times".equals(args[0]) && Files.isWritable(root)) {
                                modified = FileTime.fromMillis(946684800000L);
                                Files.setLastModifiedTime(root, modified);
                            }
                            validate(provider, args[0]);
                            validate(provider, args[0]);
                            require(Files.getLastModifiedTime(root).equals(modified),
                                    "Unchanged root was modified by repeated verification");
                        }
                        accepted = true;
                    } catch (IllegalStateException failure) {
                        if (!failure.getMessage().contains("Change directory to the game root")) {
                            throw failure;
                        }
                        accepted = false;
                    } finally {
                        provider.close();
                    }
                    require(accepted == "accepted".equals(args[1]), "Unexpected CWD validation outcome");
                }
                case "factory-tccl" -> {
                    ClassLoader previous = Thread.currentThread().getContextClassLoader();
                    LoaderConfig defaults = LoaderConfig.defaults();
                    LoaderConfig config = new LoaderConfig(defaults.pluginsDirectory(), defaults.metadataFileName(),
                            defaults.pluginExtension(), defaults.pluginIconName(), ZomboidConstants.PROVIDER_ID,
                            Environment.AUTO, false, false);
                    try (LoaderContext context = LoaderFactory.create(config)) {
                        context.getGameName();
                    }
                    require(Thread.currentThread().getContextClassLoader() == previous, "Factory TCCL leaked");
                }
                case "server-gui" -> {
                    System.setProperty("avrix.environment", "server");
                    try (KnotClassLoader loader = new KnotClassLoader(
                            new URL[0], ChildMain.class.getClassLoader())) {
                        ZomboidGameProvider provider = new ZomboidGameProvider();
                        try {
                            provider.init(loader);
                            require("true".equals(System.getProperty("java.awt.headless")), "Game is not headless");
                            require(GraphicsEnvironment.isHeadless(), "Provider initialized AWT before headless");
                            Method method = ZomboidGameProvider.class.getDeclaredMethod("isApprovalHeadless");
                            method.setAccessible(true);
                            boolean headless = (boolean) method.invoke(provider);
                            require(!headless, "Original graphical configuration was ignored");
                            require(ZomboidGameProvider.selectApprovalFrontend(Environment.SERVER, "auto", false,
                                    headless) instanceof ZomboidSwingApprovalFrontend, "Missing GUI fallback");
                        } finally {
                            provider.close();
                        }
                        require("false".equals(System.getProperty("java.awt.headless")), "Property not restored");
                    }
                }
                case "launch-tccl" -> {
                    try (KnotClassLoader loader = new KnotClassLoader(
                            new URL[0], ChildMain.class.getClassLoader())) {
                        ZomboidGameProvider provider = new ZomboidGameProvider() {
                            /**
                             * Selects the synthetic entrypoint that changes TCCL.
                             *
                             * @return test entrypoint binary name
                             */
                            @Override
                            public String getEntrypoint() {
                                return ContextChangingEntrypoint.class.getName();
                            }
                        };
                        try {
                            provider.init(loader);
                            provider.launch(new String[0]);
                            require(Thread.currentThread().getContextClassLoader()
                                    == ClassLoader.getPlatformClassLoader(), "Entrypoint TCCL was overwritten");
                        } finally {
                            provider.close();
                        }
                    }
                }
                default -> throw new IllegalArgumentException("Unknown scenario: " + args[0]);
            }
        }

        private static void validate(ZomboidGameProvider provider, String mode) throws Exception {
            if (!mode.startsWith("fallback")) {
                provider.validateLaunch();
                return;
            }
            // Exercise the non-procfs branch even when this test runs on Linux with accessible procfs.
            Method method = ZomboidGameProvider.class.getDeclaredMethod(
                    "validateRelativeWorkingDirectory", Path.class, Path.class);
            method.setAccessible(true);
            try {
                method.invoke(provider, Path.of(System.getProperty("avrix.game.dir")), Path.of("").toAbsolutePath());
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException failure) {
                    throw failure;
                }
                throw e;
            }
        }

        private static void require(boolean condition, String message) {
            if (!condition) {
                throw new IllegalStateException(message);
            }
        }
    }

    /** Synthetic game entrypoint that deliberately takes ownership of its caller's TCCL. */
    public static final class ContextChangingEntrypoint {
        private ContextChangingEntrypoint() {
        }

        /**
         * Installs a different loader that provider cleanup must not overwrite.
         *
         * @param args unused game arguments
         */
        public static void main(String[] args) {
            Thread.currentThread().setContextClassLoader(ClassLoader.getPlatformClassLoader());
        }
    }
}
