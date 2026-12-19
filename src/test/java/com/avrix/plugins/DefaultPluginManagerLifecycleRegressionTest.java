package com.avrix.plugins;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import test.loader.TestGameProvider;
import test.support.AvrixTestFixtures;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for re-entrant loading, partial irreversible failures, approval denial, and version diagnostics.
 */
class DefaultPluginManagerLifecycleRegressionTest {
    private static final List<String> EVENTS = new CopyOnWriteArrayList<>();
    private static volatile Consumer<PluginData> initializationProbe = data -> { };

    @TempDir
    private Path root;

    @BeforeEach
    void resetEvents() {
        EVENTS.clear();
        initializationProbe = data -> { };
    }

    @AfterEach
    void clearProbe() {
        initializationProbe = data -> { };
        EVENTS.clear();
    }

    @Test
    void shouldRejectAnEarlyEntrypointUntilAllBatchMixinsAreRegistered() throws Exception {
        CountDownLatch registering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MixinRegistrar registrar = name -> {
            registering.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Registration timed out");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
            EVENTS.add("registered:" + name);
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, true,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registrar);
                var executor = PluginManagerRegressionFixtures.executor(1)) {
            Path alpha = reentrantJar(state.directory().resolve("alpha.jar"), "alpha");
            Metadata meta = metadata("alpha", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            jar(state.directory().resolve("beta.jar"), "beta", "1.0.0", "mixins: [example.Beta]\n", Map.of());
            Future<?> batch = executor.submit(state.manager()::loadPlugins);
            try {
                assertThat(registering.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(alpha, null, null, meta)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("batch preparation");
                assertThat(EVENTS).isEmpty();
            } finally {
                release.countDown();
            }
            batch.get(10, TimeUnit.SECONDS);
            assertThat(EVENTS).containsExactly("registered:example.Beta", "init:alpha");
        }
    }

    @Test
    void shouldRejectBatchWhileAnotherThreadStartsADirectPlugin() throws Exception {
        try (var state = session(root, true); var executor = PluginManagerRegressionFixtures.executor(1)) {
            Path archive = reentrantJar(root.resolve("direct.jar"), "direct");
            Metadata meta = metadata("direct", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            initializationProbe = data -> {
                Future<?> batch = executor.submit(state.manager()::loadPlugins);
                assertThatThrownBy(() -> batch.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOf(IllegalStateException.class).hasMessageContaining("already in progress");
            };
            state.manager().loadPlugin(new PluginData(archive, null, null, meta));
            assertThat(EVENTS).containsExactly("init:direct");
        }
    }

    @Test
    void shouldRejectStrictDuplicatesEvenAfterDirectLoadAndAllowRetry() throws Exception {
        try (var state = session(root, true)) {
            Path first = jar(state.directory().resolve("first.jar"), "duplicate", "1.0.0", "", Map.of());
            Path second = jar(state.directory().resolve("second.jar"), "duplicate", "1.0.0", "", Map.of());
            state.manager().loadPlugin(new PluginData(first, null, null, metadata("duplicate", "1.0.0").build()));
            assertThatThrownBy(state.manager()::loadPlugins)
                    .hasRootCauseMessage("Duplicate plugin identifier [duplicate]");
            assertThat(state.manager().getLoadResults()).extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.LOADED, PluginLoadStatus.FAILED);
            Files.move(second, root.resolve("excluded.jar"));
            state.manager().loadPlugins();
            assertThat(state.manager().isLoaded("duplicate")).isTrue();
        }
    }

    @Test
    void shouldSkipReentrantDirectLoadAndKeepSingleLifecycle() throws Exception {
        try (var state = session(root, false)) {
            Path archive = reentrantJar(state.directory().resolve("reentrant.jar"), "reentrant");
            Metadata declared = metadata("reentrant", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            initializationProbe = data -> state.manager().loadPlugin(data);

            state.manager().loadPlugin(new PluginData(archive, null, null, declared));
            state.manager().close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldSkipReentrantBatchLoadAndKeepSingleLifecycle() throws Exception {
        try (var state = session(root, false)) {
            reentrantJar(state.directory().resolve("reentrant.jar"), "reentrant");
            initializationProbe = data -> state.manager().loadPlugin(data);

            state.manager().loadPlugins();
            state.manager().close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldSkipReentrantLoadPluginsFromDirectStartup() throws Exception {
        try (var state = session(root, false)) {
            Path archive = reentrantJar(state.directory().resolve("reentrant.jar"), "reentrant");
            Metadata declared = metadata("reentrant", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            initializationProbe = data -> state.manager().loadPlugins();

            state.manager().loadPlugin(new PluginData(archive, null, null, declared));
            state.manager().close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldBreakCrossThreadLoadCycleAndFinishBothLoads() throws Exception {
        try (var state = session(root, false)) {
            Path archiveA = reentrantJar(state.directory().resolve("cycle-a.jar"), "cycle-a");
            Path archiveB = reentrantJar(state.directory().resolve("cycle-b.jar"), "cycle-b");
            Metadata metaA = metadata("cycle-a", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            Metadata metaB = metadata("cycle-b", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            PluginData containerA = new PluginData(archiveA, null, null, metaA);
            PluginData containerB = new PluginData(archiveB, null, null, metaB);
            CyclicBarrier barrier = new CyclicBarrier(2);
            Set<String> firstInitializations = ConcurrentHashMap.newKeySet();
            initializationProbe = data -> {
                if (firstInitializations.add(data.id())) {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                    } catch (Exception exception) {
                        throw new IllegalStateException("Barrier failed", exception);
                    }
                }
                state.manager().loadPlugin(data.id().equals("cycle-a") ? containerB : containerA);
            };

            Throwable firstFailure;
            Throwable secondFailure;
            try (ExecutorService executor = PluginManagerRegressionFixtures.executor(2)) {
                Future<?> first = executor.submit(() -> state.manager().loadPlugin(containerA));
                Future<?> second = executor.submit(() -> state.manager().loadPlugin(containerB));
                firstFailure = awaitFailure(first);
                secondFailure = awaitFailure(second);
            }

            assertThat(firstFailure == null ^ secondFailure == null)
                    .as("exactly one cross-thread load must fail to close the ownership cycle")
                    .isTrue();
            Throwable rootCause = firstFailure != null ? firstFailure : secondFailure;
            while (rootCause.getCause() != null) {
                rootCause = rootCause.getCause();
            }
            assertThat(rootCause)
                    .hasMessageContaining("Deadlock detected")
                    .hasMessageContaining("cycle-a")
                    .hasMessageContaining("cycle-b");
            String closingPluginId = firstFailure != null ? "cycle-b" : "cycle-a";
            assertThat(state.manager().getLoadResults())
                    .filteredOn(result -> result.pluginId().equals(closingPluginId)
                            && result.status() == PluginLoadStatus.FAILED)
                    .singleElement()
                    .satisfies(result -> {
                        assertThat(result.message()).contains("Deadlock detected", "cycle-a", "cycle-b");
                        assertThat(result.errorCause()).isPresent();
                    });
            assertThat(state.manager().isLoaded("cycle-a")).isTrue();
            assertThat(state.manager().isLoaded("cycle-b")).isTrue();
        }
    }

    @Test
    void shouldRejectSharedGameAndLoaderPluginIdBeforePublishingCoreMetadata() throws Exception {
        Path directory = root.resolve("plugins");
        Files.createDirectories(directory);
        LoaderConfig config = LoaderConfig.defaults()
                .withPluginsDirectory(directory)
                .withEnvironment(Environment.BOTH);
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            DefaultPluginManager manager = new DefaultPluginManager(
                    config,
                    loader,
                    new TestGameProvider() {
                        /**
                         * Returns the loader identifier to force a provider ID collision.
                         *
                         * @return shared loader identifier
                         */
                        @Override
                        public String getId() {
                            return Constants.LOADER_ID;
                        }
                    },
                    new DefaultLoaderProvider(),
                    name -> { },
                    new PluginScanner(config),
                    new PluginManifestParser()
            );
            try {
                assertThatThrownBy(manager::init)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("GameProvider")
                        .hasMessageContaining("LoaderProvider")
                        .hasMessageContaining(Constants.LOADER_ID);
                assertThat(manager.getPlugins()).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    @Test
    void shouldAcceptPreviouslyAddedArchiveUrlWithUnnormalizedAlias() throws Exception {
        try (var state = session(root, false)) {
            Files.createDirectories(root.resolve("alias"));
            Path archive = jar(root.resolve("library.jar"), "library", "1.0.0", "", Map.of());
            URL aliasUrl = root.resolve("alias").resolve("..").resolve("library.jar").toUri().toURL();
            assertThat(aliasUrl.toExternalForm()).contains("/../");
            state.loader().addURL(aliasUrl, false);

            state.manager().loadPlugin(new PluginData(archive, null, null, metadata("library", "1.0.0").build()));

            assertThat(state.manager().isLoaded("library")).isTrue();
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldNotLoadPreviouslyAttachedLibraryAfterClassLoaderClose() throws Exception {
        AtomicInteger validations = new AtomicInteger();
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Accepts registrations after a successful fixture preflight.
             *
             * @param mixinClass declaration accepted by this fixture registrar
             */
            @Override
            public void addMixin(String mixinClass) {
            }

            /**
             * Rejects only the first preflight without poisoning mixin registration state.
             *
             * @param mixinClasses declarations from the library being prepared
             * @throws IllegalArgumentException on the first validation attempt only
             */
            @Override
            public void validateMixins(Collection<String> mixinClasses) {
                if (validations.getAndIncrement() == 0) {
                    throw new IllegalArgumentException("First preflight failed");
                }
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registrar)) {
            Path archive = jar(state.directory().resolve("library.jar"), "library", "1.0.0", "", Map.of());
            Metadata declared = metadata("library", "1.0.0").mixins(List.of("example.Mixin")).build();
            PluginData container = new PluginData(archive, null, null, declared);
            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasRootCauseMessage("First preflight failed");
            state.loader().close();

            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasMessageContaining("Failed to load plugin: library")
                    .rootCause().hasMessageContaining("not active")
                    .hasMessageContaining("restart required");
            assertThat(state.manager().isLoaded("library")).isFalse();
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.FAILED);
        }
    }

    @Test
    void shouldRetrySymlinkedArchiveByRealPathAfterRecoverableEntrypointFailure() throws Exception {
        try (var state = session(root, false)) {
            Path realArchive = reentrantJar(state.directory().resolve("retry.jar"), "retry");
            Path link = root.resolve("retry-link.jar");
            try {
                Files.createSymbolicLink(link, realArchive);
            } catch (IOException | UnsupportedOperationException | SecurityException exception) {
                Assumptions.assumeTrue(false, "Symbolic links unavailable: " + exception.getMessage());
                return;
            }
            AtomicInteger attempts = new AtomicInteger();
            initializationProbe = data -> {
                if (attempts.getAndIncrement() == 0) {
                    throw new IllegalStateException("First initialization failed");
                }
            };
            Metadata declared = new PluginManifestParser().fromJarFile(realArchive, Constants.METADATA_NAME);

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(link, null, null, declared)))
                    .hasRootCauseMessage("First initialization failed");

            state.manager().loadPlugins();

            assertThat(state.manager().isLoaded("retry")).isTrue();
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldRejectRetryAfterPartialMixinRegistrationWithoutNewRegistrarCalls() throws Exception {
        AtomicInteger validations = new AtomicInteger();
        List<String> registered = new ArrayList<>();
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Records registration attempts and fails on the second declaration.
             *
             * @param mixinClass mixin configuration requested by the fixture plugin
             */
            @Override
            public void addMixin(String mixinClass) {
                registered.add(mixinClass);
                if (registered.size() == 2) {
                    throw new IllegalStateException("Mixin registration failed");
                }
            }

            /**
             * Counts preflight validations.
             *
             * @param mixinClasses mixin configurations submitted for validation
             */
            @Override
            public void validateMixins(Collection<String> mixinClasses) {
                validations.incrementAndGet();
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registrar)) {
            Path original = jar(root.resolve("old.jar"), "retry", "1.0.0", "", Map.of());
            Metadata declared = metadata("retry", "1.0.0")
                    .mixins(List.of("example.First", "example.Second"))
                    .build();
            PluginData container = new PluginData(original, null, null, declared);
            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasRootCauseMessage("Mixin registration failed");

            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .rootCause().hasMessageContaining("partial state")
                    .hasMessageContaining("restart required");

            Path replacement = jar(root.resolve("new.jar"), "retry", "1.0.0", "", Map.of());
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(replacement, null, null, declared)))
                    .rootCause().hasMessageContaining("already attached");

            assertThat(validations).hasValue(1);
            assertThat(registered).containsExactly("example.First", "example.Second");
            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.FAILED, PluginLoadStatus.FAILED);
            assertThat(state.loader().getURLs()).containsExactly(original.toUri().toURL());
        }
    }

    @Test
    void shouldNotAttachDependentsOrSucceedRetryAfterPublishedUrlFailure() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader()) {
            /**
             * Publishes the URL before simulating an indexing failure.
             *
             * @param url archive whose URL becomes part of the classpath
             * @param indexClassResources whether class entries were requested for indexing
             * @throws IllegalStateException after the URL was published
             */
            @Override
            public synchronized void addURL(URL url, boolean indexClassResources) {
                registrations.incrementAndGet();
                super.addURL(url, indexClassResources);
                throw new IllegalStateException("Registration already published");
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false, loader, name -> { })) {
            Path base = jar(state.directory().resolve("base.jar"), "base", "1.0.0", "", Map.of());
            Path dependent = jar(state.directory().resolve("dependent.jar"), "dependent", "1.0.0",
                    "dependencies: {base: '*'}\n", Map.of());

            state.manager().loadPlugins();

            assertThat(state.manager().findLoadResult("base").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.manager().findLoadResult("dependent").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.SKIPPED);
            assertThat(state.manager().isLoaded("base")).isFalse();
            assertThat(state.loader().getURLs()).containsExactly(base.toUri().toURL());
            assertThat(state.loader().getURLs()).doesNotContain(dependent.toUri().toURL());
            assertThat(registrations).hasValue(1);
        }
    }

    @Test
    void shouldNotTreatDirectRetryAsSuccessfulAfterPublishedUrlFailure() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader()) {
            /**
             * Publishes the URL before simulating an indexing failure.
             *
             * @param url archive whose URL becomes part of the classpath
             * @param indexClassResources whether class entries were requested for indexing
             * @throws IllegalStateException after the URL was published
             */
            @Override
            public synchronized void addURL(URL url, boolean indexClassResources) {
                registrations.incrementAndGet();
                super.addURL(url, indexClassResources);
                throw new IllegalStateException("Registration already published");
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false, loader, name -> { })) {
            Path archive = jar(root.resolve("retry.jar"), "retry", "1.0.0", "", Map.of());
            PluginData container = new PluginData(archive, null, null, metadata("retry", "1.0.0").build());

            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasRootCauseMessage("Registration already published");
            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .rootCause().hasMessageContaining("restart required");

            assertThat(registrations).hasValue(1);
            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.manager().getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.FAILED);
            assertThat(state.loader().getURLs()).containsExactly(archive.toUri().toURL());
        }
    }

    @Test
    void shouldTreatNullApprovalStatusAsDenied() throws Exception {
        Path directory = root.resolve("plugins");
        Files.createDirectories(directory);
        jar(directory.resolve("null-gate.jar"), "null-gate", "1.0.0", "", Map.of());
        LoaderConfig config = LoaderConfig.defaults()
                .withPluginsDirectory(directory)
                .withEnvironment(Environment.BOTH);
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            DefaultPluginManager manager = new DefaultPluginManager(
                    config,
                    loader,
                    new TestGameProvider(),
                    new DefaultLoaderProvider(),
                    name -> { },
                    new PluginScanner(config),
                    new PluginManifestParser(),
                    (archive, meta) -> null
            );
            manager.init();
            try {
                manager.loadPlugins();

                assertThat(manager.isLoaded("null-gate")).isFalse();
                assertThat(manager.findLoadResult("null-gate"))
                        .hasValueSatisfying(result -> {
                            assertThat(result.status()).isEqualTo(PluginLoadStatus.SKIPPED);
                            assertThat(result.message()).isEqualTo("Denied by plugin policy");
                        });
                assertThat(loader.getURLs()).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    @Test
    void shouldReportSkippedCandidateForDifferentActiveVersion() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultPluginManager.class);
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (var state = session(root, false)) {
            Path old = jar(root.resolve("old.jar"), "dup", "1.0.0", "", Map.of());
            Metadata actual = metadata("dup", "1.0.0").build();
            state.manager().loadPlugin(new PluginData(old, null, null, actual));
            jar(state.directory().resolve("dup.jar"), "dup", "2.0.0", "", Map.of());

            state.manager().loadPlugins();

            PluginData active = state.manager().findPlugin("dup").orElseThrow();
            assertThat(active.metadata()).isSameAs(actual);
            assertThat(active.metadata().version()).isEqualTo("1.0.0");
            assertThat(state.manager().isLoaded("dup", "1.0.0")).isTrue();
            assertThat(state.manager().getLoadResults())
                    .filteredOn(result -> result.pluginId().equals("dup"))
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
            assertThat(state.manager().getLoadResults())
                    .filteredOn(result -> result.status() == PluginLoadStatus.SKIPPED)
                    .singleElement()
                    .satisfies(result -> assertThat(result.message())
                            .contains("1.0.0")
                            .contains("2.0.0"));
            assertThat(appender.list)
                    .anySatisfy(event -> assertThat(event.getFormattedMessage())
                            .contains("dup")
                            .contains("1.0.0")
                            .contains("2.0.0"));
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static Throwable awaitFailure(Future<?> future) throws Exception {
        try {
            future.get(10, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException exception) {
            return exception.getCause();
        }
    }

    private static Path reentrantJar(Path destination, String id) throws IOException {
        String entrypoint = ReentrantPlugin.class.getName();
        return jar(destination, id, "1.0.0", "entrypoint: " + entrypoint + "\n",
                Map.of(entrypoint.replace('.', '/') + ".class",
                        AvrixTestFixtures.classBytes(ReentrantPlugin.class)));
    }

    /**
     * Plugin entrypoint that executes the test probe during initialization.
     */
    public static final class ReentrantPlugin implements Plugin {
        private String id;

        /**
         * Creates an entrypoint for reflection-based instantiation.
         */
        ReentrantPlugin() {
        }

        /**
         * Records initialization and invokes the configured re-entrant probe.
         *
         * @param pluginData runtime descriptor supplied by the manager
         */
        @Override
        public void onInitialize(PluginData pluginData) {
            id = pluginData.id();
            EVENTS.add("init:" + id);
            initializationProbe.accept(pluginData);
        }

        /**
         * Records shutdown for this handler.
         */
        @Override
        public void onShutdown() {
            EVENTS.add("shutdown:" + id);
        }
    }
}
