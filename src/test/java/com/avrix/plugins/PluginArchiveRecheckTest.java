package com.avrix.plugins;

import com.avrix.api.GameProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.api.PluginSource;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.failingEntrypoint;
import static com.avrix.plugins.PluginManagerRegressionFixtures.replaceStoredResource;
import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that the plugin manager checks an approved archive hash again before attaching it.
 */
@DisplayName("Plugin archive integrity tests")
class PluginArchiveRecheckTest {

    @TempDir
    private Path tempRoot;

    private final List<String> registeredMixins = new ArrayList<>();
    private final MixinRegistrar mixinRegistrar = registeredMixins::add;

    private KnotClassLoader classLoader;
    private ClassLoader originalContextClassLoader;
    private DefaultPluginManager manager;

    @AfterEach
    void tearDown() throws IOException {
        try {
            if (manager != null) {
                manager.close();
            }
        } finally {
            try {
                if (classLoader != null) {
                    classLoader.close();
                }
            } finally {
                Thread.currentThread().setContextClassLoader(originalContextClassLoader);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should skip a plugin whose archive changed after approval")
    void shouldSkipArchiveChangedAfterApproval(boolean preserveAttributes) throws IOException {
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
        classLoader = new KnotClassLoader(new URL[0], ClassLoader.getSystemClassLoader());
        Thread.currentThread().setContextClassLoader(classLoader);

        Path pluginsDirectory = tempRoot.resolve("plugins");
        Path archivePath = tempRoot.resolve("recheck-plugin.jar");
        createPluginJar(archivePath);

        LoaderConfig config = new LoaderConfig(
                pluginsDirectory,
                Constants.METADATA_NAME,
                Constants.PLUGIN_EXTENSION,
                Constants.PLUGIN_ICON_NAME,
                Constants.AUTO_PROVIDER_ID,
                Environment.BOTH,
                false,
                false
        );

        PluginSource source = () -> List.of(new PluginArchive(
                archivePath.toFile(),
                "recheck-mod",
                "Recheck Mod",
                PluginArchive.SOURCE_MOD,
                Map.of(),
                false
        ));

        PluginApprovalGate mutatingGate = new PluginApprovalGate() {
            /**
             * Approves the fixture when no precomputed hash is supplied.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @return the approved status
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata) {
                return Status.APPROVED;
            }

            /**
             * Changes archive bytes after the manager computes the approved hash.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @param sha256 fingerprint computed before the fixture mutation
             * @return the approved status for the original content
             * @throws IllegalStateException if the fixture cannot be changed
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata, String sha256) {
                try {
                    if (preserveAttributes) {
                        replaceStoredResource(archive.file().toPath(), "integrity.txt", "REPLACED");
                    } else {
                        Files.writeString(archive.file().toPath(), "changed", StandardOpenOption.APPEND);
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot modify test archive", e);
                }
                return Status.APPROVED;
            }
        };

        manager = new DefaultPluginManager(
                config,
                classLoader,
                new TestGameProvider(),
                new DefaultLoaderProvider(),
                mixinRegistrar,
                new PluginScanner(config, List.of(source)),
                new PluginManifestParser(),
                mutatingGate
        );

        manager.init();
        manager.loadPlugins();

        assertThat(manager.getPlugins()).doesNotContainKey("recheck-plugin");
        assertThat(manager.findLoadResult("recheck-plugin")).hasValueSatisfying(result -> {
            assertThat(result.status()).isEqualTo(PluginLoadStatus.FAILED);
            assertThat(result.message()).contains("changed between approval and load");
        });
        assertThat(classLoader.getURLs()).isEmpty();
        assertThat(classLoader.findResource("integrity.txt")).isNull();
        assertThat(classLoader.findResource("regression/Failure.class")).isNull();
        assertThat(classLoader.isClassLoaded("regression.Failure")).isFalse();
        assertThat(registeredMixins).isEmpty();
    }

    private static void createPluginJar(Path destination) throws IOException {
        String yaml = """
                    schema: %d
                    id: recheck-plugin
                    name: Recheck Plugin
                    version: 1.0.0
                    environment: both
                    entrypoint: regression.Failure
                    mixins: [regression.Mixin]
                    """.formatted(Constants.METADATA_SCHEMA);
        writeStoredJar(destination, Map.of(
                Constants.METADATA_NAME, yaml.getBytes(StandardCharsets.UTF_8),
                "integrity.txt", "ORIGINAL".getBytes(StandardCharsets.UTF_8),
                "regression/Failure.class", failingEntrypoint()));
    }

    /**
     * Minimal game provider used by the integrity test.
     */
    private static final class TestGameProvider implements GameProvider {
        /**
         * Identifies the core independently of the archive under integrity checking.
         *
         * @return {@code recheck-game}
         */
        @Override
        public String getId() {
            return "recheck-game";
        }

        /**
         * Accepts initialization without preparing a game runtime.
         */
        @Override
        public void init() {
        }

        /**
         * Accepts launch requests without starting a game process.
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
         * @return {@code Recheck Game}
         */
        @Override
        public String getName() {
            return "Recheck Game";
        }

        /**
         * Supplies the semantic version used for core dependency resolution.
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
         * Describes a launch location without changing files.
         *
         * @return the normalized working directory
         */
        @Override
        public Path getLaunchDirectory() {
            return Paths.get(".").toAbsolutePath().normalize();
        }

        /**
         * Supports common fixture entrypoints without selecting a concrete side.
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
         * @return the fixture game entrypoint name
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
         * Supplies the fixture core's license label.
         *
         * @return {@code MIT}
         */
        @Override
        public String getLicense() {
            return "MIT";
        }

        /**
         * Omits contact endpoints from fixture metadata.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }
    }
}
