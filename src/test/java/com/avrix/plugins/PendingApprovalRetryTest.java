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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.avrix.plugins.PluginManagerRegressionFixtures.replaceStoredResource;
import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/**
 * Tests that pending approvals can be resolved and loaded in the same plugin-manager run.
 */
@DisplayName("Pending approval retry tests")
class PendingApprovalRetryTest {

    @TempDir
    private Path tempRoot;

    private final MixinRegistrar mixinRegistrar = mixinName -> {
    };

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

    @Test
    @DisplayName("Should load a pending plugin after flushPending resolves it")
    void shouldLoadPendingPluginAfterFlush() throws Exception {
        List<String> hashes = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        DefaultPluginManager manager = createManager(gateResolvingAfterFlush(hashes, calls));
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(tempRoot.resolve("pending-plugin.jar"))));

        manager.init();
        manager.loadPlugins();

        assertThat(manager.getPlugins()).containsKey("pending-plugin");
        assertThat(manager.getLoadResults())
                .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                .containsExactly(tuple("pending-plugin", PluginLoadStatus.LOADED));
        assertThat(hashes).containsExactly(expectedHash, expectedHash);
        assertThat(calls).containsExactly("evaluate", "flush", "evaluate");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "denied", "flush-failure"})
    @DisplayName("Should skip unapproved plugins after pending resolution and retain trusted independent plugins")
    void shouldSkipPluginWithoutResolvedApproval(String outcome) throws IOException {
        AtomicBoolean flushed = new AtomicBoolean();
        List<String> calls = new ArrayList<>();
        PluginApprovalGate pendingGate = new PluginApprovalGate() {
            /**
             * Keeps the source unapproved while allowing the trusted control archive.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @return pending initially, and the selected unapproved status after flushing
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata) {
                if (archive.trusted()) {
                    return Status.APPROVED;
                }
                calls.add("evaluate");
                return flushed.get() && "denied".equals(outcome) ? Status.DENIED : Status.PENDING;
            }

            /**
             * Records pending resolution and optionally simulates a non-fatal approval UI failure.
             *
             * @throws IllegalStateException when the failure outcome is selected
             */
            @Override
            public void flushPending() {
                calls.add("flush");
                flushed.set(true);
                if ("flush-failure".equals(outcome)) {
                    throw new IllegalStateException("Fixture approval failed");
                }
            }
        };
        DefaultPluginManager manager = createManager(pendingGate);

        manager.init();
        PluginManagerRegressionFixtures.jar(tempRoot.resolve("plugins").resolve("independent.jar"),
                "independent", "1.0.0", "", Map.of());
        manager.loadPlugins();

        assertThat(manager.getPlugins()).doesNotContainKey("pending-plugin");
        assertThat(manager.isLoaded("independent")).isTrue();
        assertThat(calls).containsExactly("evaluate", "flush", "evaluate");
        assertThat(manager.getLoadResults())
                .extracting(PluginLoadResult::pluginId, PluginLoadResult::status)
                .contains(tuple("pending-plugin", PluginLoadStatus.SKIPPED));
        assertThat(manager.findLoadResult("pending-plugin")).hasValueSatisfying(result ->
                assertThat(result.message()).isEqualTo("denied".equals(outcome)
                        ? "Denied by plugin policy" : "Pending approval"));
        assertThat(classLoader.getURLs()).containsExactly(
                tempRoot.resolve("plugins").resolve("independent.jar").toUri().toURL());
    }

    @Test
    @DisplayName("Should reject changed pending content before retrying approval or attaching its URL")
    void shouldRejectArchiveChangedDuringPendingApproval() throws IOException {
        AtomicBoolean flushed = new AtomicBoolean();
        List<String> hashes = new ArrayList<>();
        PluginApprovalGate gate = new PluginApprovalGate() {
            /**
             * Approves the trusted control archive and resolves the source archive only after flushing.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @return the status selected for the fixture's current approval phase
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata) {
                return archive.trusted() || flushed.get() ? Status.APPROVED : Status.PENDING;
            }

            /**
             * Records every hash-bound approval attempt for the source archive.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @param sha256 manager-supplied content fingerprint
             * @return the current fixture approval status
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata, String sha256) {
                if (!archive.trusted()) {
                    hashes.add(sha256);
                }
                return evaluate(archive, metadata);
            }

            /**
             * Changes valid archive bytes without changing size or modification time while approval is pending.
             *
             * @throws IllegalStateException if the fixture cannot be rewritten
             */
            @Override
            public void flushPending() {
                try {
                    replaceStoredResource(tempRoot.resolve("pending-plugin.jar"), "integrity.txt", "REPLACED");
                } catch (IOException exception) {
                    throw new IllegalStateException("Cannot replace pending fixture", exception);
                }
                flushed.set(true);
            }
        };
        DefaultPluginManager manager = createManager(gate);
        manager.init();
        PluginManagerRegressionFixtures.jar(tempRoot.resolve("plugins").resolve("independent.jar"),
                "independent", "1.0.0", "", Map.of());

        manager.loadPlugins();

        assertThat(flushed).isTrue();
        assertThat(hashes).singleElement().asString().matches("[0-9a-f]{64}");
        assertThat(manager.findLoadResult("pending-plugin")).hasValueSatisfying(result -> {
            assertThat(result.status()).isEqualTo(PluginLoadStatus.SKIPPED);
            assertThat(result.message()).isEqualTo("Archive changed during approval");
        });
        assertThat(manager.isLoaded("pending-plugin")).isFalse();
        assertThat(manager.isLoaded("independent")).isTrue();
        assertThat(classLoader.getURLs()).containsExactly(
                tempRoot.resolve("plugins").resolve("independent.jar").toUri().toURL());
        assertThat(classLoader.findResource("integrity.txt")).isNull();
    }

    private PluginApprovalGate gateResolvingAfterFlush(List<String> hashes, List<String> calls) {
        AtomicBoolean flushed = new AtomicBoolean();
        return new PluginApprovalGate() {
            /**
             * Resolves the archive only after the pending batch is flushed.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @return pending before flushing, approved afterwards
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata) {
                return flushed.get() ? Status.APPROVED : Status.PENDING;
            }

            /**
             * Records the manager's hash and approval call order.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @param sha256 manager-supplied content fingerprint
             * @return the current fixture approval status
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata, String sha256) {
                hashes.add(sha256);
                calls.add("evaluate");
                return evaluate(archive, metadata);
            }

            /**
             * Resolves this fixture's pending batch without changing its archive.
             */
            @Override
            public void flushPending() {
                calls.add("flush");
                flushed.set(true);
            }
        };
    }

    private DefaultPluginManager createManager(PluginApprovalGate gate) throws IOException {
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
        classLoader = new KnotClassLoader(new URL[0], ClassLoader.getSystemClassLoader());
        Thread.currentThread().setContextClassLoader(classLoader);

        Path pluginsDirectory = tempRoot.resolve("plugins");
        Path archivePath = tempRoot.resolve("pending-plugin.jar");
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
                "pending-mod",
                "Pending Mod",
                PluginArchive.SOURCE_MOD,
                Map.of(),
                false
        ));

        manager = new DefaultPluginManager(
                config,
                classLoader,
                new TestGameProvider(),
                new DefaultLoaderProvider(),
                mixinRegistrar,
                new PluginScanner(config, List.of(source)),
                new PluginManifestParser(),
                gate
        );
        return manager;
    }

    private static void createPluginJar(Path destination) throws IOException {
        String yaml = """
                    schema: %d
                    id: pending-plugin
                    name: Pending Plugin
                    version: 1.0.0
                    environment: both
                    """.formatted(Constants.METADATA_SCHEMA);
        writeStoredJar(destination, Map.of(
                Constants.METADATA_NAME, yaml.getBytes(StandardCharsets.UTF_8),
                "integrity.txt", "ORIGINAL".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Minimal game provider used by the pending approval tests.
     */
    private static final class TestGameProvider implements GameProvider {
        /**
         * Identifies the core descriptor independently of the pending user plugin.
         *
         * @return {@code pending-game}
         */
        @Override
        public String getId() {
            return "pending-game";
        }

        /**
         * Accepts initialization without starting a game runtime.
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
         * @return {@code Pending Game}
         */
        @Override
        public String getName() {
            return "Pending Game";
        }

        /**
         * Supplies the core semantic version used in dependency resolution.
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
         * Describes a launch location without modifying files.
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
         * Supplies a placeholder class that is never launched.
         *
         * @return the fixture game entrypoint name
         */
        @Override
        public String getEntrypoint() {
            return "com.dummy.Main";
        }

        /**
         * Supplies author attribution for core metadata.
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
         * Omits contact endpoints from the core descriptor.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }
    }
}
