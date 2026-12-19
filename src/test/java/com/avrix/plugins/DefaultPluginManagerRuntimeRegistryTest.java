package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import test.loader.TestGameProvider;

import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies authoritative runtime versions, reserved core IDs and already completed initialization across batches.
 */
class DefaultPluginManagerRuntimeRegistryTest {
    @TempDir
    private Path root;

    @ParameterizedTest
    @ValueSource(strings = {"base", Constants.LOADER_ID, TestGameProvider.ID})
    void shouldRejectIncompatibleRuntimeDependenciesBeforeAttachment(String dependency) throws Exception {
        List<String> registered = new ArrayList<>();
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registered::add)) {
            if ("base".equals(dependency)) {
                Path base = jar(root.resolve("base.jar"), "base", "1.0.0", "", Map.of());
                state.manager().loadPlugin(new PluginData(base, null, null, metadata("base", "1.0.0").build()));
            }
            Path child = jar(root.resolve("child.jar"), "child", "1.0.0", "", Map.of());
            Metadata declared = metadata("child", "1.0.0").dependencies(Map.of(dependency, ">=99.0.0"))
                    .mixins(List.of("regression.ChildMixin")).entrypoint("regression.NeverStarted").build();
            List<URL> before = List.of(state.loader().getURLs());

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(child, null, null, declared)))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .rootCause().hasMessageContaining(dependency).hasMessageContaining(">=99.0.0")
                    .hasMessageContaining("loaded version");

            assertThat(state.manager().isLoaded("child")).isFalse();
            assertThat(state.manager().findLoadResult("child").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.loader().getURLs()).containsExactlyElementsOf(before);
            assertThat(registered).isEmpty();
        }
    }

    @Test
    void shouldAcceptCompatibleUserAndCoreDependenciesOnTrustedDirectLoad() throws Exception {
        try (var state = session(root, false)) {
            Path base = jar(root.resolve("base.jar"), "base", "1.2.3", "", Map.of());
            state.manager().loadPlugin(new PluginData(base, null, null, metadata("base", "1.2.3").build()));
            Path child = jar(root.resolve("child.jar"), "child", "1.0.0", "", Map.of());
            String loaderVersion = state.manager().findPlugin(Constants.LOADER_ID).orElseThrow().metadata().version();
            Metadata declared = metadata("child", "1.0.0").dependencies(Map.of(
                    "base", "^1.0.0", TestGameProvider.ID, "1.0.0", Constants.LOADER_ID, loaderVersion)).build();

            state.manager().loadPlugin(new PluginData(child, null, null, declared));

            assertThat(state.manager().findPlugin("child").orElseThrow().metadata()).isSameAs(declared);
            assertThat(state.manager().findLoadResult("child").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.LOADED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {Constants.LOADER_ID, TestGameProvider.ID})
    void shouldRejectPhysicalContainersClaimingCoreIds(String id) throws Exception {
        try (var state = session(root, false)) {
            PluginData original = state.manager().findPlugin(id).orElseThrow();
            Path fake = jar(root.resolve("fake.jar"), id, "99.0.0", "", Map.of());

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(fake, null, null,
                    metadata(id, "99.0.0").build()))).hasRootCauseMessage(
                    "Plugin ID [" + id + "] is reserved for a core component");

            assertThat(state.manager().findPlugin(id).orElseThrow()).isSameAs(original);
            assertThat(original.isSynthetic()).isTrue();
            assertThat(state.loader().getURLs()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldResolvePreviouslyLoadedDependencyOutsideScan(boolean strict) throws Exception {
        try (var state = session(root, strict)) {
            Path base = jar(root.resolve("base.jar"), "base", "1.0.0", "", Map.of());
            state.manager().loadPlugin(new PluginData(base, null, null, metadata("base", "1.0.0").build()));
            jar(state.directory().resolve("child.jar"), "child", "1.0.0",
                    "dependencies: {base: '>=1.0.0'}\n", Map.of());

            state.manager().loadPlugins();

            assertThat(state.manager().isLoaded("child")).isTrue();
            assertThat(state.manager().findPlugin("base").orElseThrow().pluginPath()).isEqualTo(base);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldUseLoadedVersionInsteadOfNewDiskCandidate(boolean strict) throws Exception {
        try (var state = session(root, strict)) {
            Path base = jar(root.resolve("old.jar"), "base", "1.0.0", "", Map.of());
            Metadata actual = metadata("base", "1.0.0").build();
            state.manager().loadPlugin(new PluginData(base, null, null, actual));
            jar(state.directory().resolve("base.jar"), "base", "2.0.0", "", Map.of());
            jar(state.directory().resolve("child.jar"), "child", "1.0.0",
                    "dependencies: {base: '>=2.0.0'}\n", Map.of());
            jar(state.directory().resolve("independent.jar"), "independent", "1.0.0", "", Map.of());

            if (strict) {
                assertThatThrownBy(state.manager()::loadPlugins)
                        .hasMessageContaining("Failed to resolve plugin load order");
            } else {
                state.manager().loadPlugins();
                assertThat(state.manager().isLoaded("independent")).isTrue();
            }

            assertThat(state.manager().isLoaded("child")).isFalse();
            assertThat(state.manager().isLoaded("base", "1.0.0")).isTrue();
            assertThat(state.manager().findPlugin("base").orElseThrow().metadata()).isSameAs(actual);
            assertThat(state.manager().findPlugin("base").orElseThrow().pluginPath()).isEqualTo(base);
            assertThat(List.of(state.loader().getURLs()))
                    .doesNotContain(state.directory().resolve("base.jar").toUri().toURL());
        }
    }

    @Test
    void shouldNotApplyOldOrderingOrOverrideDeclaredRuntimeMetadata() throws Exception {
        try (var state = session(root, false)) {
            Path base = jar(root.resolve("base.jar"), "base", "1.0.0", "", Map.of());
            Metadata actual = metadata("base", "1.0.0").loadAfter("child").build();
            state.manager().loadPlugin(new PluginData(base, null, null, actual));
            jar(state.directory().resolve("child.jar"), "child", "1.0.0",
                    "dependencies: {base: '*'}\nloadBefore: [base]\n", Map.of());

            state.manager().loadPlugins();

            assertThat(state.manager().isLoaded("child")).isTrue();
            assertThat(state.manager().findPlugin("base").orElseThrow().metadata()).isSameAs(actual);
            assertThat(state.manager().findPlugin("child").orElseThrow().metadata().loadBefore())
                    .containsExactly("base");
        }
    }

    @Test
    void shouldResolveGenuineCoreDependenciesWithOriginalDescriptors() throws Exception {
        try (var state = session(root, false)) {
            jar(state.directory().resolve("child.jar"), "child", "1.0.0",
                    "dependencies: {" + Constants.LOADER_ID + ": '*', " + TestGameProvider.ID + ": '*'}\n", Map.of());
            PluginData loader = state.manager().findPlugin(Constants.LOADER_ID).orElseThrow();
            PluginData game = state.manager().findPlugin(TestGameProvider.ID).orElseThrow();

            state.manager().loadPlugins();

            assertThat(state.manager().isLoaded("child")).isTrue();
            assertThat(state.manager().findPlugin(Constants.LOADER_ID).orElseThrow().metadata())
                    .isSameAs(loader.metadata());
            assertThat(state.manager().findPlugin(TestGameProvider.ID).orElseThrow().metadata())
                    .isSameAs(game.metadata());
            assertThat(state.manager().getUserPlugins()).extracting(PluginData::id).containsExactly("child");
        }
    }

    @Test
    void shouldRejectDirectVersionReplacementDuringResolution() throws Exception {
        Path directory = root.resolve("plugins");
        Path old = jar(root.resolve("old.jar"), "base", "1.0.0", "", Map.of());
        jar(directory.resolve("base.jar"), "base", "2.0.0", "", Map.of());
        Path child = jar(directory.resolve("child.jar"), "child", "1.0.0",
                "dependencies: {base: '>=2.0.0'}\n", Map.of());
        LoaderConfig config = LoaderConfig.defaults().withPluginsDirectory(directory).withEnvironment(Environment.BOTH);
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            DefaultPluginManager manager = new DefaultPluginManager(config, loader, new TestGameProvider(),
                    new DefaultLoaderProvider(), name -> {}, new PluginScanner(config), new PluginManifestParser()) {
                /**
                 * Attempts to replace a resolved dependency before the batch can attach its archives.
                 *
                 * @param candidates approved descriptors for this discovery run
                 * @return the original order after the conflicting request is rejected
                 * @throws IllegalStateException if the candidate graph cannot be resolved
                 */
                @Override
                public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
                    List<Metadata> sorted = super.resolvePluginLoadOrder(candidates);
                    PluginData stale = new PluginData(old, null, null, metadata("base", "1.0.0").build());
                    assertThatThrownBy(() -> loadPlugin(stale))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("batch preparation");
                    return sorted;
                }
            };
            manager.init();
            try {
                manager.loadPlugins();

                assertThat(manager.isLoaded("base", "2.0.0")).isTrue();
                assertThat(manager.isLoaded("child")).isTrue();
                assertThat(loader.getURLs()).contains(child.toUri().toURL()).doesNotContain(old.toUri().toURL());
            } finally {
                manager.close();
            }
        }
    }
}
