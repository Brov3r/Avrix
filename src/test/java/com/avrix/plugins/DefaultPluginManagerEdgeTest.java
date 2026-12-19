package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import test.plugin.ErrorThrowingPlugin;
import test.plugin.LifecyclePlugin;
import test.plugin.PhaseTracker;
import test.plugin.ShutdownFailingPlugin;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.groups.Tuple.tuple;
import static com.avrix.plugins.PluginManagerRegressionFixtures.awaitBlockedOn;
import static com.avrix.plugins.PluginManagerRegressionFixtures.executor;

/**
 * Edge-case unit tests for {@link DefaultPluginManager} failure handling, lifecycle, and reporting.
 */
@DisplayName("DefaultPluginManager Edge Case Tests")
class DefaultPluginManagerEdgeTest {

    private static final int SCHEMA = Constants.METADATA_SCHEMA;
    private static Runnable initializationProbe = () -> {};
    private final List<DefaultPluginManager> managers = new ArrayList<>();

    @TempDir
    private Path tempRoot;

    private final MixinRegistrar mixinRegistrar = mixinClass -> {
    };

    private Path pluginsDirectory;
    private KnotClassLoader classLoader;
    private ClassLoader originalContextClassLoader;

    @BeforeEach
    void setUp() {
        PhaseTracker.reset();
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
        pluginsDirectory = tempRoot.resolve("plugins");
        classLoader = new KnotClassLoader(new URL[0], ClassLoader.getSystemClassLoader());
        Thread.currentThread().setContextClassLoader(classLoader);
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            managers.forEach(DefaultPluginManager::close);
        } finally {
            try {
                if (classLoader != null) {
                    classLoader.close();
                }
            } finally {
                initializationProbe = () -> {};
                PhaseTracker.reset();
                Thread.currentThread().setContextClassLoader(originalContextClassLoader);
            }
        }
    }

    @Nested
    @DisplayName("Metadata Parse Failures")
    class MetadataFailureTests {

        @Test
        @DisplayName("Should abort in strict mode and report the corrupt archive as failed")
        void shouldAbortOnCorruptMetadataInStrictMode() throws IOException {
            DefaultPluginManager manager = createManager(true);
            manager.init();

            Files.writeString(pluginsDirectory.resolve("corrupt-plugin.jar"), "NOT_A_ZIP_ARCHIVE");

            assertThatThrownBy(manager::loadPlugins)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to parse plugin metadata: corrupt-plugin.jar");

            assertThat(manager.getLoadResults())
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .contains(tuple("corrupt-plugin.jar", PluginLoadStatus.FAILED));
        }

        @Test
        @DisplayName("Should report a corrupt archive as failed and still load valid plugins in non-strict mode")
        void shouldContinueAfterCorruptMetadataInNonStrictMode() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            Files.writeString(pluginsDirectory.resolve("corrupt-plugin.jar"), "NOT_A_ZIP_ARCHIVE");
            createPluginJar(pluginsDirectory.resolve("valid-plugin.jar"), "valid-plugin", "");

            manager.loadPlugins();

            assertThat(manager.getPlugins()).containsKey("valid-plugin");
            assertThat(manager.getLoadResults())
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .contains(
                            tuple("corrupt-plugin.jar", PluginLoadStatus.FAILED),
                            tuple("valid-plugin", PluginLoadStatus.LOADED)
                    );
        }
    }

    @Nested
    @DisplayName("Dependency Resolver Failures")
    class ResolverFailureTests {

        @Test
        @DisplayName("Should abort in strict mode on duplicate plugin identifiers")
        void shouldAbortOnDuplicateIdentifiersInStrictMode() throws IOException {
            DefaultPluginManager manager = createManager(true);
            manager.init();

            createPluginJar(pluginsDirectory.resolve("first.jar"), "duplicate-plugin", "");
            createPluginJar(pluginsDirectory.resolve("second.jar"), "duplicate-plugin", "");

            assertThatThrownBy(manager::loadPlugins)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to resolve plugin load order");

            assertThat(manager.getLoadResults())
                    .hasSize(2)
                    .extracting(PluginLoadResult::status)
                    .containsOnly(PluginLoadStatus.FAILED);
            assertThat(manager.getPlugins()).doesNotContainKey("duplicate-plugin");
        }

        @Test
        @DisplayName("Should abort in strict mode when a user plugin reuses a core identifier")
        void shouldAbortOnReservedIdentifierInStrictMode() throws IOException {
            DefaultPluginManager manager = createManager(true);
            manager.init();

            createPluginJar(
                    pluginsDirectory.resolve("reserved.jar"),
                    "dummy-game",
                    ""
            );

            Throwable thrown = catchThrowable(manager::loadPlugins);

            assertThat(thrown)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to resolve plugin load order");
            assertThat(thrown.getCause())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Duplicate plugin identifier");
        }

        @Test
        @DisplayName("Should reject duplicate candidates and load independent plugins in non-strict mode")
        void shouldLoadIndependentCandidatesOnResolverFailureInNonStrictMode() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            createPluginJar(pluginsDirectory.resolve("first.jar"), "duplicate-plugin", "");
            createPluginJar(pluginsDirectory.resolve("second.jar"), "duplicate-plugin", "");
            createPluginJar(pluginsDirectory.resolve("third.jar"), "independent-plugin", "");

            manager.loadPlugins();

            assertThat(manager.getLoadResults())
                    .hasSize(3)
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .containsExactly(
                            tuple("duplicate-plugin", PluginLoadStatus.SKIPPED),
                            tuple("duplicate-plugin", PluginLoadStatus.LOADED),
                            tuple("independent-plugin", PluginLoadStatus.LOADED)
                    );
            assertThat(manager.getPlugins())
                    .containsOnlyKeys(
                            "dummy-game",
                            Constants.LOADER_ID,
                            "java",
                            "duplicate-plugin",
                            "independent-plugin"
                    );
        }
    }

    @Nested
    @DisplayName("Lifecycle & Close Semantics")
    class LifecycleTests {

        @Test
        @DisplayName("Should make close idempotent and keep shutting down plugins after one throws")
        void shouldCloseIdempotentlyAndIsolateShutdownFailures() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            createPluginJar(
                    pluginsDirectory.resolve("lifecycle-plugin.jar"),
                    "lifecycle-plugin",
                    LifecyclePlugin.class.getName(),
                    LifecyclePlugin.class
            );
            createPluginJar(
                    pluginsDirectory.resolve("shutdown-failing-plugin.jar"),
                    "shutdown-failing-plugin",
                    ShutdownFailingPlugin.class.getName(),
                    ShutdownFailingPlugin.class
            );

            manager.loadPlugins();
            manager.close();

            assertThat(PhaseTracker.events()).containsExactly(
                    "init:lifecycle",
                    "init:shutdown-failing",
                    "shutdown:shutdown-failing",
                    "shutdown:lifecycle"
            );

            manager.close();

            assertThat(PhaseTracker.events()).containsExactly(
                    "init:lifecycle",
                    "init:shutdown-failing",
                    "shutdown:shutdown-failing",
                    "shutdown:lifecycle"
            );
            assertThat(manager.getPlugins()).isEmpty();
        }

        @Test
        @DisplayName("Should ignore a duplicate loadPlugin call after the first successful load")
        void shouldIgnoreDuplicateLoadPluginAfterSuccess() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            Path jarPath = pluginsDirectory.resolve("lifecycle-plugin.jar");
            createPluginJar(
                    jarPath,
                    "lifecycle-plugin",
                    LifecyclePlugin.class.getName(),
                    LifecyclePlugin.class
            );

            Metadata containerMetadata = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("lifecycle-plugin")
                    .name("Lifecycle plugin")
                    .version("1.0.0")
                    .environment(Environment.BOTH)
                    .entrypoint(LifecyclePlugin.class.getName())
                    .build();

            PluginData container = new PluginData(jarPath.toFile(), null, null, containerMetadata);

            manager.loadPlugin(container);
            manager.loadPlugin(container);

            assertThat(PhaseTracker.events()).containsExactly("init:lifecycle");
        }

        @Test
        @DisplayName("Should initialize a plugin only once under concurrent loadPlugin calls")
        void shouldInitializePluginOnlyOnceUnderConcurrentLoads() throws Exception {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            Path jarPath = pluginsDirectory.resolve("lifecycle-plugin.jar");
            createPluginJar(
                    jarPath,
                    "lifecycle-plugin",
                    BlockingEntrypoint.class.getName(),
                    BlockingEntrypoint.class
            );

            Metadata metadata = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("lifecycle-plugin")
                    .name("Lifecycle plugin")
                    .version("1.0.0")
                    .environment(Environment.BOTH)
                    .entrypoint(BlockingEntrypoint.class.getName())
                    .build();
            PluginData container = new PluginData(jarPath.toFile(), null, null, metadata);

            int threadCount = 8;
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch requested = new CountDownLatch(threadCount - 1);
            initializationProbe = () -> awaitRelease(entered, release);
            AtomicReference<Thread> owner = new AtomicReference<>();
            try (ExecutorService executor = executor(threadCount)) {
                List<Future<?>> futures = new ArrayList<>(threadCount);
                List<AtomicReference<Thread>> contenders = new ArrayList<>();
                Future<?> first = executor.submit(() -> {
                    owner.set(Thread.currentThread());
                    manager.loadPlugin(container);
                });
                try {
                    assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                    for (int i = 1; i < threadCount; i++) {
                        AtomicReference<Thread> contender = new AtomicReference<>();
                        contenders.add(contender);
                        futures.add(executor.submit(() -> {
                            contender.set(Thread.currentThread());
                            requested.countDown();
                            manager.loadPlugin(container);
                        }));
                    }
                    assertThat(requested.await(10, TimeUnit.SECONDS)).isTrue();
                    for (int i = 0; i < futures.size(); i++) {
                        awaitBlockedOn(futures.get(i), contenders.get(i).get(), owner.get());
                    }
                } finally {
                    release.countDown();
                }
                first.get(10, TimeUnit.SECONDS);
                for (Future<?> future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }
            }

            assertThat(PhaseTracker.events()).containsExactly("init:blocking");
            assertThat(manager.getLoadResults())
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .containsExactly(tuple("lifecycle-plugin", PluginLoadStatus.LOADED));
        }

        @Test
        @DisplayName("Should not block close while a plugin entrypoint is initializing")
        void shouldNotBlockCloseWhilePluginIsInitializing() throws Exception {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            Path jarPath = pluginsDirectory.resolve("blocking-plugin.jar");
            createPluginJar(
                    jarPath,
                    "blocking-plugin",
                    BlockingEntrypoint.class.getName(),
                    BlockingEntrypoint.class
            );
            Metadata metadata = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("blocking-plugin")
                    .name("Blocking plugin")
                    .version("1.0.0")
                    .environment(Environment.BOTH)
                    .entrypoint(BlockingEntrypoint.class.getName())
                    .build();
            PluginData container = new PluginData(jarPath.toFile(), null, null, metadata);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            initializationProbe = () -> awaitRelease(entered, release);

            try (ExecutorService loader = executor(1);
                    ExecutorService closer = executor(1)) {
                Future<?> loadFuture = loader.submit(() -> {
                    manager.loadPlugin(container);
                    return null;
                });

                try {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    Future<?> closeFuture = closer.submit(manager::close);
                    assertThatCode(() -> closeFuture.get(2, TimeUnit.SECONDS)).doesNotThrowAnyException();
                } finally {
                    release.countDown();
                }
                loadFuture.get(5, TimeUnit.SECONDS);
            }

            assertThat(manager.getPlugins()).isEmpty();
            assertThat(PhaseTracker.events()).containsExactly("init:blocking", "shutdown:blocking");
        }

        @Test
        @DisplayName("Should reject a direct load when the plugin environment is incompatible")
        void shouldRejectDirectLoadForIncompatibleEnvironment() throws Exception {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            Path jarPath = pluginsDirectory.resolve("server-only.jar");
            createPluginJar(jarPath, "server-only", "");

            Metadata metadata = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("server-only")
                    .name("Server only")
                    .version("1.0.0")
                    .environment(Environment.SERVER)
                    .build();

            assertThatThrownBy(() -> manager.loadPlugin(new PluginData(jarPath.toFile(), null, null, metadata)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("not compatible with environment");
        }

        @Test
        @DisplayName("Should reject loadPlugins and loadPlugin after close")
        void shouldRejectLoadingAfterClose() {
            DefaultPluginManager manager = createManager(false);
            manager.init();
            manager.close();

            assertThatThrownBy(manager::loadPlugins)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("PluginManager is closed");

            assertThatThrownBy(() -> manager.loadPlugin(new PluginData(createMeta("late-plugin", "1.0.0"))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("PluginManager is closed");
        }
    }

    @Nested
    @DisplayName("Load Reporting & Disabled Filters")
    class ReportingTests {

        @Test
        @DisplayName("Should match disabled.txt entries case-insensitively by ID and archive name")
        void shouldMatchDisabledEntriesCaseInsensitively() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            createPluginJar(pluginsDirectory.resolve("id-disabled.jar"), "upper-id", "");
            createPluginJar(pluginsDirectory.resolve("name-disabled.JAR"), "name-upper", "");
            createPluginJar(pluginsDirectory.resolve("enabled-plugin.jar"), "enabled-plugin", "");

            Files.writeString(pluginsDirectory.resolve(Constants.DISABLED_PLUGINS_FILE_NAME), """
                    # Disabled entries are case-insensitive
                    UPPER-ID
                    NAME-DISABLED.JAR
                    """);

            manager.loadPlugins();

            assertThat(manager.getPlugins())
                    .containsKey("enabled-plugin")
                    .doesNotContainKeys("upper-id", "name-upper");
            assertThat(manager.getLoadResults())
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .contains(
                            tuple("upper-id", PluginLoadStatus.SKIPPED),
                            tuple("name-disabled.JAR", PluginLoadStatus.SKIPPED),
                            tuple("enabled-plugin", PluginLoadStatus.LOADED)
                    );
        }

        @Test
        @DisplayName("Should report LOADED, FAILED, and SKIPPED outcomes in a single run")
        void shouldReportAllLoadStatuses() throws IOException {
            DefaultPluginManager manager = createManager(false);
            manager.init();

            createPluginJar(pluginsDirectory.resolve("valid-plugin.jar"), "valid-plugin", "");
            createPluginJar(
                    pluginsDirectory.resolve("failing-plugin.jar"),
                    "failing-plugin",
                    ErrorThrowingPlugin.class.getName(),
                    ErrorThrowingPlugin.class
            );
            createPluginJar(pluginsDirectory.resolve("skipped-plugin.jar"), "skipped-plugin", "");

            Files.writeString(pluginsDirectory.resolve(Constants.DISABLED_PLUGINS_FILE_NAME), "skipped-plugin\n");

            manager.loadPlugins();

            assertThat(manager.getPlugins())
                    .containsKey("valid-plugin")
                    .doesNotContainKeys("failing-plugin", "skipped-plugin");
            assertThat(manager.getLoadResults())
                    .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                    .contains(
                            tuple("valid-plugin", PluginLoadStatus.LOADED),
                            tuple("failing-plugin", PluginLoadStatus.FAILED),
                            tuple("skipped-plugin", PluginLoadStatus.SKIPPED)
                    );
        }
    }

    private DefaultPluginManager createManager(boolean strict) {
        LoaderConfig config = new LoaderConfig(
                pluginsDirectory,
                Constants.METADATA_NAME,
                Constants.PLUGIN_EXTENSION,
                Constants.PLUGIN_ICON_NAME,
                Constants.AUTO_PROVIDER_ID,
                Environment.BOTH,
                true,
                strict
        );

        GameProvider gameProvider = new DummyGameProvider();
        LoaderProvider loaderProvider = new DefaultLoaderProvider();

        DefaultPluginManager manager = new DefaultPluginManager(
                config,
                classLoader,
                gameProvider,
                loaderProvider,
                mixinRegistrar,
                new PluginScanner(config),
                new PluginManifestParser()
        );
        managers.add(manager);
        return manager;
    }

    private static void awaitRelease(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Initialization was not released");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Initialization interrupted", exception);
        }
    }

    /**
     * Shares per-test lifecycle synchronization with the parent-loaded test.
     */
    public static final class BlockingEntrypoint implements Plugin {
        /**
         * Records initialization and waits for the current test's release signal.
         *
         * @param pluginData descriptor supplied by the manager
         * @throws AssertionError if the controlling test fails to release initialization
         */
        @Override
        public void onInitialize(PluginData pluginData) {
            PhaseTracker.record("init:blocking");
            initializationProbe.run();
        }

        /**
         * Records cleanup, including initialization that completed after manager shutdown.
         */
        @Override
        public void onShutdown() {
            PhaseTracker.record("shutdown:blocking");
        }
    }

    private Metadata createMeta(String id, String version) {
        return new Metadata.Builder()
                .schema(SCHEMA)
                .id(id)
                .name(id + " plugin")
                .version(version)
                .environment(Environment.BOTH)
                .build();
    }

    /**
     * Creates a plugin archive containing an optional entrypoint class and generated metadata.
     *
     * @param destination target JAR path
     * @param id          plugin identifier written to the manifest
     * @param entrypoint  entrypoint class name, or blank for a library-only plugin
     * @param classes     classes to copy into the archive
     * @throws IOException if the archive cannot be written
     */
    private void createPluginJar(Path destination, String id, String entrypoint, Class<?>... classes)
            throws IOException {
        Files.createDirectories(destination.getParent());

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(destination))) {
            for (Class<?> clazz : classes) {
                String classPath = clazz.getName().replace('.', '/') + ".class";
                try (var classBytes = clazz.getClassLoader().getResourceAsStream(classPath)) {
                    if (classBytes == null) {
                        throw new IllegalStateException("Class resource not found: " + classPath);
                    }
                    jos.putNextEntry(new JarEntry(classPath));
                    jos.write(classBytes.readAllBytes());
                    jos.closeEntry();
                }
            }

            StringBuilder yaml = new StringBuilder("""
                    schema: %d
                    id: %s
                    name: %s
                    version: 1.0.0
                    environment: both
                    """.formatted(SCHEMA, id, id + " plugin"));

            if (entrypoint != null && !entrypoint.isBlank()) {
                yaml.append("entrypoint: ").append(entrypoint).append('\n');
            }

            jos.putNextEntry(new JarEntry(Constants.METADATA_NAME));
            jos.write(yaml.toString().getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }

    /**
     * Minimal game provider used to register a core descriptor during manager initialization.
     */
    private static final class DummyGameProvider implements GameProvider {

        /**
         * Identifies the fixture core used by reserved-ID checks.
         *
         * @return {@code dummy-game}
         */
        @Override
        public String getId() {
            return "dummy-game";
        }

        /**
         * Accepts initialization without preparing a game runtime.
         */
        @Override
        public void init() {
        }

        /**
         * Accepts launch requests without starting a process.
         *
         * @param args unused fixture launch arguments
         */
        @Override
        public void launch(String[] args) {
        }

        /**
         * Supplies arguments for the non-launching fixture.
         *
         * @return an empty argument array
         */
        @Override
        public String[] getLaunchArgs() {
            return new String[0];
        }

        /**
         * Supplies the fixture core's display name.
         *
         * @return {@code Dummy Game}
         */
        @Override
        public String getName() {
            return "Dummy Game";
        }

        /**
         * Supplies the semantic version used by fixture dependencies.
         *
         * @return {@code 1.0.0}
         */
        @Override
        public String getNormalizedVersion() {
            return "1.0.0";
        }

        /**
         * Supplies the unmodified fixture version.
         *
         * @return {@code 1.0.0}
         */
        @Override
        public String getRawVersion() {
            return "1.0.0";
        }

        /**
         * Describes the launch location without accessing game files.
         *
         * @return the normalized working directory
         */
        @Override
        public Path getLaunchDirectory() {
            return Paths.get(".").toAbsolutePath().normalize();
        }

        /**
         * Supports common fixture entrypoints without selecting a side.
         *
         * @return the both-sides environment
         */
        @Override
        public Environment getEnvironment() {
            return Environment.BOTH;
        }

        /**
         * Supplies a placeholder game class that is never launched.
         *
         * @return the fixture entrypoint name
         */
        @Override
        public String getEntrypoint() {
            return "com.dummy.Main";
        }

        /**
         * Supplies author attribution for the core descriptor.
         *
         * @return the fixture author list
         */
        @Override
        public List<String> getAuthors() {
            return List.of("Test Author");
        }

        /**
         * Supplies the fixture core's license.
         *
         * @return {@code MIT}
         */
        @Override
        public String getLicense() {
            return "MIT";
        }

        /**
         * Omits contact endpoints from the fixture descriptor.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }
    }
}
