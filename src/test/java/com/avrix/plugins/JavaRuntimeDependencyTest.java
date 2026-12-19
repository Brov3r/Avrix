package com.avrix.plugins;

import com.avrix.api.LoaderProvider;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import test.loader.TestGameProvider;
import test.plugin.PhaseTracker;
import test.support.AvrixTestFixtures;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies Java runtime dependencies through the existing core registry and manifest loading paths.
 */
class JavaRuntimeDependencyTest {
    @TempDir
    private Path root;

    @BeforeEach
    void resetLifecycle() {
        PhaseTracker.reset();
    }

    @AfterEach
    void clearLifecycle() {
        PhaseTracker.reset();
    }

    @ParameterizedTest
    @CsvSource({
            "25, 25.0.0",
            "25.0.4, 25.0.4",
            "25.0.4.1+8-vendor, 25.0.4",
            "26.1.2.3-ea+9-vendor, 26.1.2"
    })
    void shouldNormalizeOnlyRuntimeFeatureInterimAndUpdate(String raw, String expected) {
        assertThat(JavaRuntimeComponent.metadata(Runtime.Version.parse(raw)).version()).isEqualTo(expected);
    }

    @Test
    @ResourceLock(Resources.LOCALE)
    void shouldNormalizeRuntimeVersionWithAsciiDigitsUnderArabicFormatLocale() {
        Locale previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));

            assertThat(JavaRuntimeComponent.metadata(Runtime.Version.parse("25.0.4.1+8-vendor")).version())
                    .isEqualTo("25.0.4");
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Environment.class, names = {"CLIENT", "SERVER"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldPublishRealRuntimeAsSyntheticCoreOnBothSides(Environment environment) throws Exception {
        String oldVersion = System.getProperty("java.version");
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            System.setProperty("java.version", "not-a-runtime-version");
            LoaderConfig config = AvrixTestFixtures.config(root.resolve("plugins")).withEnvironment(environment);
            var manager = new DefaultPluginManager(config, loader, new TestGameProvider(), new DefaultLoaderProvider(),
                    name -> {}, new PluginScanner(config), new PluginManifestParser());
            try {
                manager.init();
                PluginData java = manager.findPlugin("java").orElseThrow();

                assertThat(java.isSynthetic()).isTrue();
                assertThat(java.metadata().name()).isEqualTo("Java");
                assertThat(java.metadata().version()).isEqualTo(runtimeVersion());
                assertThat(java.metadata().environment()).isEqualTo(Environment.BOTH);
                assertThat(java.getPluginPath()).isEmpty();
                assertThat(java.instances()).isEmpty();
                assertThat(java.metadata().entrypointsFor(environment)).isEmpty();
                assertThat(java.metadata().mixinsFor(environment)).isEmpty();
                assertThat(manager.isLoaded("java")).isTrue();
                assertThat(manager.isLoaded("java", runtimeVersion())).isTrue();
                assertThat(manager.isLoaded("java", incompatibleConstraint())).isFalse();
                assertThat(manager.getUserPlugins()).isEmpty();

                List<Metadata> cores = List.of(
                        manager.findPlugin(TestGameProvider.ID).orElseThrow().metadata(),
                        manager.findPlugin(Constants.LOADER_ID).orElseThrow().metadata(),
                        java.metadata());
                assertThat(manager.resolvePluginLoadOrder(cores)).isEmpty();
                manager.loadPlugins();
                assertThat(manager.getLoadResults()).isEmpty();
                assertThat(loader.getURLs()).isEmpty();
            } finally {
                manager.close();
            }
            assertThat(manager.findPlugin("java")).isEmpty();
            assertThat(PhaseTracker.events()).isEmpty();
        } finally {
            if (oldVersion == null) {
                System.clearProperty("java.version");
            } else {
                System.setProperty("java.version", oldVersion);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldLoadCompatibleSchema2DirectlyOrInBatchAndKeepSchema1Compatible(boolean batch) throws Exception {
        try (var state = session(root, false)) {
            Path modern = dependencyJar((batch ? state.directory() : root).resolve("modern.jar"), "modern", 2,
                    ">=" + runtimeVersion(), """
                            entrypoints:
                              main: [test.plugin.LifecyclePlugin]
                            """);
            if (batch) {
                dependencyJar(state.directory().resolve("legacy.jar"), "legacy", 1, "*", """
                        entrypoint: test.plugin.LifecyclePlugin
                        loadAfter: [modern]
                        """);
                state.manager().loadPlugins();
            } else {
                Metadata descriptor = new PluginManifestParser().fromJarFile(modern, Constants.METADATA_NAME);
                state.manager().loadPlugin(new PluginData(modern, null, null, descriptor));
            }

            assertThat(state.manager().findPlugin("modern").orElseThrow().metadata().schema()).isEqualTo(2);
            assertThat(state.manager().findLoadResult("modern").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.LOADED);
            assertThat(state.manager().getUserPlugins()).extracting(PluginData::id)
                    .containsExactlyElementsOf(batch ? List.of("legacy", "modern") : List.of("modern"));
            if (batch) {
                assertThat(state.manager().findPlugin("legacy").orElseThrow().metadata().schema()).isEqualTo(1);
                assertThat(state.manager().getLoadResults()).extracting(PluginLoadResult::pluginId)
                        .containsExactly("modern", "legacy");
            }
            assertThat(state.manager().findPlugin("java").orElseThrow().instances()).isEmpty();
            assertThat(PhaseTracker.events())
                    .containsExactlyElementsOf(batch ? List.of("init:lifecycle", "init:lifecycle")
                            : List.of("init:lifecycle"));
        }
        assertThat(PhaseTracker.events()).containsExactlyElementsOf(batch
                ? List.of("init:lifecycle", "init:lifecycle", "shutdown:lifecycle", "shutdown:lifecycle")
                : List.of("init:lifecycle", "shutdown:lifecycle"));
    }

    @Test
    void shouldRejectIncompatibleDirectDependencyBeforeAnyAttachmentOrLifecycle() throws Exception {
        List<String> registered = new ArrayList<>();
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registered::add)) {
            Path jar = dependencyJar(root.resolve("incompatible.jar"), "incompatible", 2, incompatibleConstraint(), """
                    entrypoints:
                      main: [test.plugin.LifecyclePlugin]
                    mixins:
                      common: [example.NeverRegisteredMixin]
                    """);
            Metadata descriptor = new PluginManifestParser().fromJarFile(jar, Constants.METADATA_NAME);

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(jar, null, null, descriptor)))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .rootCause().hasMessageContaining("Plugin [incompatible]").hasMessageContaining("[java]")
                    .hasMessageContaining(incompatibleConstraint()).hasMessageContaining(runtimeVersion());

            assertThat(state.manager().isLoaded("incompatible")).isFalse();
            assertThat(state.manager().findLoadResult("incompatible").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.loader().getURLs()).isEmpty();
            assertThat(registered).isEmpty();
            assertThat(PhaseTracker.events()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldKeepExistingStrictPolicyForIncompatibleJavaBatchDependencies(boolean strict) throws Exception {
        List<String> registered = new ArrayList<>();
        try (var state = new PluginManagerRegressionFixtures.Session(root, strict,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registered::add)) {
            Path incompatible = dependencyJar(state.directory().resolve("incompatible.jar"), "incompatible", 2,
                    incompatibleConstraint(), """
                            entrypoints:
                              main: [test.plugin.LifecyclePlugin]
                            mixins:
                              common: [example.NeverRegisteredMixin]
                            """);
            PluginManagerRegressionFixtures.jar(state.directory().resolve("independent.jar"), "independent", "1.0.0",
                    "", Map.of());

            if (strict) {
                assertThatThrownBy(state.manager()::loadPlugins)
                        .hasMessageContaining("Failed to resolve plugin load order")
                        .rootCause().hasMessageContaining("Plugin [incompatible]").hasMessageContaining("[java]")
                        .hasMessageContaining(incompatibleConstraint()).hasMessageContaining(runtimeVersion());
                assertThat(state.loader().getURLs()).isEmpty();
            } else {
                state.manager().loadPlugins();
                assertThat(state.manager().isLoaded("independent")).isTrue();
            }

            PluginLoadResult failure = state.manager().findLoadResult("incompatible").orElseThrow();
            assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED);
            assertThat(failure.message()).contains("incompatible", "java", incompatibleConstraint(), runtimeVersion());
            assertThat(state.manager().isLoaded("incompatible")).isFalse();
            assertThat(state.loader().getURLs()).doesNotContain(incompatible.toUri().toURL());
            assertThat(registered).isEmpty();
            assertThat(PhaseTracker.events()).isEmpty();
        }
    }

    @Test
    void shouldRejectDirectJavaImpersonationAndRetainTheRealRuntime() throws Exception {
        try (var state = session(root, false)) {
            PluginData original = state.manager().findPlugin("java").orElseThrow();
            Path fake = dependencyJar(root.resolve("fake.jar"), "java", 2, null, "");
            Metadata descriptor = new PluginManifestParser().fromJarFile(fake, Constants.METADATA_NAME);

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(fake, null, null, descriptor)))
                    .hasRootCauseMessage("Plugin ID [java] is reserved for a core component");

            assertThat(state.manager().findPlugin("java").orElseThrow()).isSameAs(original);
            assertThat(state.manager().getUserPlugins()).isEmpty();
            assertThat(state.loader().getURLs()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldProtectGenuineJavaDescriptorFromBatchImpersonation(boolean strict) throws Exception {
        try (var state = session(root, strict)) {
            Metadata original = state.manager().findPlugin("java").orElseThrow().metadata();
            Path fake = dependencyJar(state.directory().resolve("fake.jar"), "java", 2, null,
                    "entrypoints: {main: [test.plugin.LifecyclePlugin]}\n");
            dependencyJar(state.directory().resolve("consumer.jar"), "consumer", 2, runtimeVersion(), "");

            if (strict) {
                assertThatThrownBy(state.manager()::loadPlugins)
                        .hasMessageContaining("Failed to resolve plugin load order")
                        .rootCause().hasMessageContaining("Duplicate plugin identifier [java]");
                assertThat(state.manager().getUserPlugins()).isEmpty();
            } else {
                state.manager().loadPlugins();
                assertThat(state.manager().isLoaded("consumer")).isTrue();
                assertThat(state.manager().findLoadResult("java").orElseThrow().message())
                        .contains("Duplicate plugin identifier [java]");
                assertThat(state.manager().findLoadResult("java").orElseThrow().status())
                        .isEqualTo(PluginLoadStatus.FAILED);
            }

            assertThat(state.manager().findPlugin("java").orElseThrow().metadata()).isSameAs(original);
            assertThat(state.manager().isLoaded("java", runtimeVersion())).isTrue();
            assertThat(state.manager().getUserPlugins()).extracting(PluginData::id).doesNotContain("java");
            assertThat(state.loader().getURLs()).doesNotContain(fake.toUri().toURL());
            assertThat(PhaseTracker.events()).isEmpty();
        }
    }

    @Test
    void shouldReserveJavaInResolverEvenWithoutRegisteredCore() {
        var resolver = new DependencyResolver(List.of());
        Metadata fake = metadata("java", "1.0.0").build();
        Metadata consumer = metadata("consumer", "1.0.0").dependencies(Map.of("java", "*")).build();
        Metadata independent = metadata("independent", "1.0.0").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThatThrownBy(() -> resolver.resolve(List.of(fake)))
                .hasMessage("Plugin ID [java] is reserved for a core component");
        assertThat(resolver.resolveAvailable(List.of(fake, consumer, independent), failures::add))
                .containsExactly(independent);
        assertThat(failures).extracting(PluginLoadResult::pluginId).containsExactly("java", "consumer");
        assertThat(failures.getFirst().message()).contains("reserved", "java");
        assertThat(failures.getLast().message()).contains("missing component [java]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GameProvider", "LoaderProvider"})
    void shouldRejectProviderJavaIdBeforePublishingAnyCore(String conflictingProvider) throws Exception {
        Metadata fake = metadata("java", "1.0.0").build();
        var game = new TestGameProvider() {
            /**
             * Returns a conflicting descriptor only for the game-provider fixture.
             *
             * @return the claimed Java descriptor or the ordinary game metadata
             */
            @Override
            public Metadata getMetadata() {
                return conflictingProvider.equals("GameProvider") ? fake : super.getMetadata();
            }
        };
        LoaderProvider delegate = new DefaultLoaderProvider();
        LoaderProvider loaderProvider = (LoaderProvider) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{LoaderProvider.class}, (proxy, method, args) ->
                        conflictingProvider.equals("LoaderProvider") && method.getName().equals("getMetadata")
                                ? fake : method.invoke(delegate, args));
        LoaderConfig config = AvrixTestFixtures.config(root.resolve("plugins"));
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            var manager = new DefaultPluginManager(config, loader, game, loaderProvider, name -> {},
                    new PluginScanner(config), new PluginManifestParser());
            try {
                assertThatThrownBy(manager::init).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(conflictingProvider).hasMessageContaining("[java]")
                        .hasMessageContaining("reserved").hasMessageContaining("Java runtime");
                assertThat(manager.getPlugins()).isEmpty();
                assertThatThrownBy(manager::loadPlugins).hasMessageContaining("not initialized");
                assertThat(loader.getURLs()).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    private Path dependencyJar(Path path, String id, int schema, String constraint, String declarations)
            throws IOException {
        String manifest = AvrixTestFixtures.manifest(id, "1.0.0")
                .replace("schema: " + Constants.METADATA_SCHEMA, "schema: " + schema);
        if (constraint != null) {
            manifest += "dependencies: {java: '" + constraint + "'}\n";
        }
        AvrixTestFixtures.writeTextJar(path, Map.of(Constants.METADATA_NAME, manifest + declarations));
        return path;
    }

    private static String runtimeVersion() {
        Runtime.Version version = Runtime.version();
        return version.feature() + "." + version.interim() + "." + version.update();
    }

    private static String incompatibleConstraint() {
        return ">=" + (Runtime.version().feature() + 1) + ".0.0";
    }
}
