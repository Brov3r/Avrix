package com.avrix.plugins;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import test.support.AvrixTestFixtures;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.avrix.plugins.PluginManagerRegressionFixtures.failingEntrypoint;
import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static com.avrix.plugins.PluginManagerRegressionFixtures.marker;
import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static com.avrix.plugins.PluginManagerRegressionFixtures.replaceStoredResource;
import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies physical JAR preconditions and immutable attachment identity without requiring hot reload.
 */
class DefaultPluginManagerAttachmentIntegrityTest {
    @TempDir
    private Path root;

    @ParameterizedTest
    @ValueSource(strings = {"missing", "directory", "corrupt"})
    void shouldRejectInvalidPhysicalArchivesBeforeRegistration(String kind) throws Exception {
        try (var state = session(root, false)) {
            Path archive = root.resolve(kind + ".jar");
            if ("directory".equals(kind)) {
                Files.createDirectory(archive);
            } else if ("corrupt".equals(kind)) {
                Files.writeString(archive, "not a ZIP archive");
            }

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(archive, null, null,
                    metadata("invalid", "1.0.0").build()))).hasMessageContaining("Failed to load plugin: invalid");

            assertThat(state.manager().findLoadResult("invalid").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.manager().isLoaded("invalid")).isFalse();
            assertThat(state.manager().getUserPlugins()).isEmpty();
            assertThat(state.loader().getURLs()).isEmpty();
        }
    }

    @Test
    void shouldRetainTrustedDirectLoadingAndIdempotenceWithoutEmbeddedMetadata() throws Exception {
        try (var state = session(root, false)) {
            Path archive = root.resolve("trusted.jar");
            AvrixTestFixtures.writeTextJar(archive, Map.of());
            PluginData container = new PluginData(archive, null, null, metadata("trusted", "1.0.0").build());

            state.manager().loadPlugin(container);
            PluginData loaded = state.manager().findPlugin("trusted").orElseThrow();
            state.manager().loadPlugin(container);

            assertThat(state.manager().findPlugin("trusted").orElseThrow()).isSameAs(loaded);
            assertThat(loaded.isSynthetic()).isFalse();
            assertThat(state.manager().getLoadResults()).hasSize(1);
            assertThat(state.loader().getURLs()).containsExactly(archive.toUri().toURL());
        }
    }

    @Test
    void shouldRejectReplacementAfterFailedEntrypointWithoutPublishingNewMetadata() throws Exception {
        try (var state = session(root, false)) {
            Path first = jar(root.resolve("old.jar"), "retry", "1.0.0", "", Map.of(
                    "regression/Failure.class", failingEntrypoint(), "regression/Shared.class", marker("OLD")));
            Path replacement = jar(root.resolve("new.jar"), "retry", "2.0.0", "",
                    Map.of("regression/Shared.class", marker("NEW")));
            Metadata original = metadata("retry", "1.0.0").entrypoint("regression.Failure").build();
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(first, null, null, original)))
                    .hasRootCauseMessage("Regression initialization failed");

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(replacement, null, null,
                    metadata("retry", "2.0.0").build()))).hasRootCauseInstanceOf(IllegalStateException.class)
                    .rootCause().hasMessageContaining("already attached").hasMessageContaining("restart");

            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.loader().getURLs()).containsExactly(first.toUri().toURL());
            assertThat(marker(state.loader())).isEqualTo("OLD");
        }
    }

    @Test
    void shouldRejectChangedMetadataOnPreparedRetryOfTheSamePath() throws Exception {
        try (var state = session(root, false)) {
            Path archive = jar(root.resolve("retry.jar"), "retry", "1.0.0", "",
                    Map.of("regression/Failure.class", failingEntrypoint()));
            Metadata original = metadata("retry", "1.0.0").entrypoint("regression.Failure").build();
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(archive, null, null, original)))
                    .hasRootCauseMessage("Regression initialization failed");

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(archive, null, null,
                    metadata("retry", "2.0.0").build()))).rootCause().hasMessageContaining("already attached");

            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.loader().getURLs()).containsExactly(archive.toUri().toURL());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRejectChangedBytesBeforeRepeatingFailedPreflight(boolean preserveAttributes) throws Exception {
        AtomicInteger validations = new AtomicInteger();
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Rejects unexpected registration after the failing preflight.
             *
             * @param mixinClass declaration that must never reach registration
             * @throws AssertionError whenever invoked
             */
            @Override
            public void addMixin(String mixinClass) {
                throw new AssertionError("Preflight should prevent registration");
            }

            /**
             * Records the first preflight and simulates a recoverable validation failure.
             *
             * @param mixinClasses declarations belonging to the attached fixture
             * @throws IllegalArgumentException whenever validation is attempted
             */
            @Override
            public void validateMixins(Collection<String> mixinClasses) {
                validations.incrementAndGet();
                throw new IllegalArgumentException("Invalid fixture mixin");
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registrar)) {
            Path archive = root.resolve("retry.jar");
            writeStoredJar(archive, Map.of("integrity.txt", "ORIGINAL".getBytes(StandardCharsets.UTF_8)));
            Metadata declared = metadata("retry", "1.0.0").mixins(List.of("regression.Mixin")).build();
            PluginData container = new PluginData(archive, null, null, declared);
            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasRootCauseMessage("Invalid fixture mixin");
            if (preserveAttributes) {
                replaceStoredResource(archive, "integrity.txt", "REPLACED");
            } else {
                Files.writeString(archive, "\nchanged", StandardOpenOption.APPEND);
            }

            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .rootCause().hasMessageContaining("already attached");

            assertThat(validations).hasValue(1);
            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.loader().getURLs()).containsExactly(archive.toUri().toURL());
        }
    }

    @Test
    void shouldRetryUnchangedArchiveAfterRecoverablePreflightFailure() throws Exception {
        AtomicInteger validations = new AtomicInteger();
        AtomicInteger registrations = new AtomicInteger();
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Records the configuration registered after successful retry validation.
             *
             * @param mixinClass configuration requested by the retried plugin
             */
            @Override
            public void addMixin(String mixinClass) {
                registrations.incrementAndGet();
            }

            /**
             * Rejects only the first preflight without changing registrar state.
             *
             * @param mixinClasses configurations belonging to the unchanged archive
             * @throws IllegalArgumentException on the first attempt only
             */
            @Override
            public void validateMixins(Collection<String> mixinClasses) {
                if (validations.incrementAndGet() == 1) {
                    throw new IllegalArgumentException("Recoverable fixture preflight");
                }
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), registrar)) {
            Path archive = jar(root.resolve("retry.jar"), "retry", "1.0.0", "", Map.of());
            PluginData container = new PluginData(archive, null, null,
                    metadata("retry", "1.0.0").mixins(List.of("regression.Mixin")).build());
            assertThatThrownBy(() -> state.manager().loadPlugin(container))
                    .hasRootCauseMessage("Recoverable fixture preflight");

            state.manager().loadPlugin(container);

            assertThat(validations).hasValue(2);
            assertThat(registrations).hasValue(1);
            assertThat(state.manager().isLoaded("retry")).isTrue();
            assertThat(state.manager().getLoadResults()).extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.FAILED, PluginLoadStatus.LOADED);
            assertThat(state.loader().getURLs()).containsExactly(archive.toUri().toURL());
        }
    }

    @Test
    void shouldProtectIdentityAfterPartialMixinRegistration() throws Exception {
        AtomicInteger registered = new AtomicInteger();
        try (var state = new PluginManagerRegressionFixtures.Session(root, false,
                new KnotClassLoader(new URL[0], getClass().getClassLoader()), name -> {
                    registered.incrementAndGet();
                    throw new IllegalStateException("Partial registration");
                })) {
            Path original = jar(root.resolve("old.jar"), "retry", "1.0.0", "", Map.of());
            Path replacement = jar(root.resolve("new.jar"), "retry", "2.0.0", "", Map.of());
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(original, null, null,
                    metadata("retry", "1.0.0").mixins(List.of("regression.Mixin")).build())))
                    .hasRootCauseMessage("Partial registration");

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(replacement, null, null,
                    metadata("retry", "2.0.0").build()))).rootCause().hasMessageContaining("already attached");

            assertThat(registered).hasValue(1);
            assertThat(state.loader().getURLs()).containsExactly(original.toUri().toURL());
        }
    }

    @Test
    void shouldProtectIdentityWhenUrlRegistrationThrowsAfterPublishingTheUrl() throws Exception {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader()) {
            /**
             * Publishes the irreversible URL before simulating a later indexing failure.
             *
             * @param url archive whose URL becomes part of the classpath
             * @param indexClassResources whether the manager requested an index
             * @throws NullPointerException if {@code url} is null
             * @throws IllegalArgumentException if the URL cannot be represented as a valid URI
             * @throws IllegalStateException after the real registration completes
             */
            @Override
            public synchronized void addURL(URL url, boolean indexClassResources) {
                super.addURL(url, indexClassResources);
                throw new IllegalStateException("Registration already published");
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false, loader, name -> {})) {
            Path original = jar(root.resolve("original.jar"), "retry", "1.0.0", "", Map.of());
            Path replacement = jar(root.resolve("replacement.jar"), "retry", "1.0.0", "", Map.of());
            Metadata declared = metadata("retry", "1.0.0").build();
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(original, null, null, declared)))
                    .hasRootCauseMessage("Registration already published");

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(replacement, null, null, declared)))
                    .rootCause().hasMessageContaining("already attached");

            assertThat(state.loader().getURLs()).containsExactly(original.toUri().toURL());
            assertThat(state.manager().isLoaded("retry")).isFalse();
        }
    }

    @Test
    void shouldKeepSuccessfulPluginWhenAnotherPathClaimsItsId() throws Exception {
        try (var state = session(root, false)) {
            Path original = jar(root.resolve("first.jar"), "library", "1.0.0", "", Map.of());
            Path replacement = jar(root.resolve("second.jar"), "library", "1.0.0", "", Map.of());
            Metadata declared = metadata("library", "1.0.0").build();
            state.manager().loadPlugin(new PluginData(original, null, null, declared));
            PluginData active = state.manager().findPlugin("library").orElseThrow();

            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(replacement, null, null, declared)))
                    .rootCause().hasMessageContaining("already attached");

            assertThat(state.manager().findPlugin("library").orElseThrow()).isSameAs(active);
            assertThat(state.loader().getURLs()).containsExactly(original.toUri().toURL());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRejectChangedArchiveOnLaterBatchAfterFailedDirectStart(boolean strict) throws Exception {
        try (var state = session(root, strict)) {
            Path original = jar(root.resolve("original.jar"), "retry", "1.0.0", "",
                    Map.of("regression/Failure.class", failingEntrypoint()));
            assertThatThrownBy(() -> state.manager().loadPlugin(new PluginData(original, null, null,
                    metadata("retry", "1.0.0").entrypoint("regression.Failure").build())))
                    .hasRootCauseMessage("Regression initialization failed");
            Path replacement = jar(state.directory().resolve("retry.jar"), "retry", "2.0.0", "", Map.of());
            jar(state.directory().resolve("independent.jar"), "independent", "1.0.0", "", Map.of());

            if (strict) {
                assertThatThrownBy(state.manager()::loadPlugins)
                        .hasMessageContaining("Plugin preparation failed: retry");
            } else {
                state.manager().loadPlugins();
                assertThat(state.manager().isLoaded("independent")).isTrue();
            }

            assertThat(state.manager().isLoaded("retry")).isFalse();
            assertThat(state.manager().findLoadResult("retry").orElseThrow().status())
                    .isEqualTo(PluginLoadStatus.FAILED);
            assertThat(state.loader().getURLs()).doesNotContain(replacement.toUri().toURL());
        }
    }
}
