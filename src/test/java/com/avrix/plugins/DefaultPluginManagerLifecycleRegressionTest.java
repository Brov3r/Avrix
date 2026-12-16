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
import org.junit.jupiter.api.AfterEach;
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
import java.util.concurrent.CopyOnWriteArrayList;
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
    Path root;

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
    void shouldSkipReentrantDirectLoadAndKeepSingleLifecycle() throws Exception {
        try (var state = session(root, false)) {
            Path archive = reentrantJar(state.directory.resolve("reentrant.jar"), "reentrant");
            Metadata declared = metadata("reentrant", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            initializationProbe = data -> state.manager.loadPlugin(data);

            state.manager.loadPlugin(new PluginData(archive, null, null, declared));
            state.manager.close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager.getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldSkipReentrantBatchLoadAndKeepSingleLifecycle() throws Exception {
        try (var state = session(root, false)) {
            reentrantJar(state.directory.resolve("reentrant.jar"), "reentrant");
            initializationProbe = data -> state.manager.loadPlugin(data);

            state.manager.loadPlugins();
            state.manager.close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager.getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
        }
    }

    @Test
    void shouldSkipReentrantLoadPluginsFromDirectStartup() throws Exception {
        try (var state = session(root, false)) {
            Path archive = reentrantJar(state.directory.resolve("reentrant.jar"), "reentrant");
            Metadata declared = metadata("reentrant", "1.0.0").entrypoint(ReentrantPlugin.class.getName()).build();
            initializationProbe = data -> state.manager.loadPlugins();

            state.manager.loadPlugin(new PluginData(archive, null, null, declared));
            state.manager.close();

            assertThat(EVENTS).containsExactly("init:reentrant", "shutdown:reentrant");
            assertThat(state.manager.getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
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
            assertThatThrownBy(() -> state.manager.loadPlugin(container))
                    .hasRootCauseMessage("Mixin registration failed");

            assertThatThrownBy(() -> state.manager.loadPlugin(container))
                    .rootCause().hasMessageContaining("partial state")
                    .hasMessageContaining("restart required");

            Path replacement = jar(root.resolve("new.jar"), "retry", "1.0.0", "", Map.of());
            assertThatThrownBy(() -> state.manager.loadPlugin(new PluginData(replacement, null, null, declared)))
                    .rootCause().hasMessageContaining("already attached");

            assertThat(validations).hasValue(1);
            assertThat(registered).containsExactly("example.First", "example.Second");
            assertThat(state.manager.isLoaded("retry")).isFalse();
            assertThat(state.manager.getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.FAILED, PluginLoadStatus.FAILED);
            assertThat(state.loader.getURLs()).containsExactly(original.toUri().toURL());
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
            Path base = jar(state.directory.resolve("base.jar"), "base", "1.0.0", "", Map.of());
            Path dependent = jar(state.directory.resolve("dependent.jar"), "dependent", "1.0.0",
                    "dependencies: {base: '*'}\n", Map.of());

            state.manager.loadPlugins();

            assertThat(state.manager.findLoadResult("base").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.manager.findLoadResult("dependent").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.SKIPPED);
            assertThat(state.manager.isLoaded("base")).isFalse();
            assertThat(state.loader.getURLs()).containsExactly(base.toUri().toURL());
            assertThat(state.loader.getURLs()).doesNotContain(dependent.toUri().toURL());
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

            assertThatThrownBy(() -> state.manager.loadPlugin(container))
                    .hasRootCauseMessage("Registration already published");
            assertThatThrownBy(() -> state.manager.loadPlugin(container))
                    .rootCause().hasMessageContaining("restart required");

            assertThat(registrations).hasValue(1);
            assertThat(state.manager.isLoaded("retry")).isFalse();
            assertThat(state.manager.getLoadResults())
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.FAILED);
            assertThat(state.loader.getURLs()).containsExactly(archive.toUri().toURL());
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
            state.manager.loadPlugin(new PluginData(old, null, null, actual));
            jar(state.directory.resolve("dup.jar"), "dup", "2.0.0", "", Map.of());

            state.manager.loadPlugins();

            PluginData active = state.manager.findPlugin("dup").orElseThrow();
            assertThat(active.metadata()).isSameAs(actual);
            assertThat(active.metadata().version()).isEqualTo("1.0.0");
            assertThat(state.manager.isLoaded("dup", "1.0.0")).isTrue();
            assertThat(state.manager.getLoadResults())
                    .filteredOn(result -> result.pluginId().equals("dup"))
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.SKIPPED, PluginLoadStatus.LOADED);
            assertThat(state.manager.getLoadResults())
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
        public ReentrantPlugin() {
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
