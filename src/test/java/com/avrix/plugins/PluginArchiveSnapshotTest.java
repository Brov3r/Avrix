package com.avrix.plugins;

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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import test.loader.TestGameProvider;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.replaceStoredResource;
import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies archive snapshot integrity across approval and plugin manager lifecycles.
 */
@DisplayName("Plugin archive snapshot tests")
class PluginArchiveSnapshotTest {

    private static final String RESOURCE_NAME = "integrity.txt";
    private static final String ORIGINAL_VALUE = "ORIGINAL";
    private static final String REPLACED_VALUE = "REPLACED";

    @TempDir
    private Path tempRoot;

    /**
     * Creates a test instance for isolated fixture execution.
     */
    PluginArchiveSnapshotTest() {
    }

    /**
     * Verifies that a trusted archive changed during the first gate evaluation is not attached.
     *
     * @throws Exception if fixtures or archive operations fail
     */
    @Test
    @DisplayName("Should fail a trusted archive changed during the first evaluation")
    void shouldRejectTrustedArchiveChangedDuringFirstEvaluation() throws Exception {
        Path pluginsDirectory = tempRoot.resolve("plugins");
        Path archive = writePluginJar(pluginsDirectory.resolve("trusted-snapshot.jar"),
                "trusted-snapshot", "mixins: [regression.SnapshotMixin]");
        LoaderConfig config = config(pluginsDirectory);
        List<String> hashes = new ArrayList<>();
        List<String> registeredMixins = new ArrayList<>();
        PluginApprovalGate gate = new PluginApprovalGate() {
            /**
             * Approves the fixture without content-bound verification.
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
             * Replaces a stored equal-length resource while approving the trusted archive.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @param sha256 manager-supplied content fingerprint, expected to be null for trusted archives
             * @return the approved status for the original archive content
             * @throws IllegalStateException if the fixture archive cannot be rewritten
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata, String sha256) {
                hashes.add(sha256);
                try {
                    replaceStoredResource(archive.file().toPath(), RESOURCE_NAME, REPLACED_VALUE);
                } catch (IOException exception) {
                    throw new IllegalStateException("Cannot replace trusted fixture", exception);
                }
                return Status.APPROVED;
            }
        };

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            DefaultPluginManager manager = manager(config, loader, registeredMixins::add,
                    new PluginScanner(config), gate);
            try {
                manager.init();
                manager.loadPlugins();

                assertThat(hashes).hasSize(1);
                assertThat(hashes.getFirst()).isNull();
                assertThat(manager.findPlugin("trusted-snapshot")).isEmpty();
                assertThat(manager.findLoadResult("trusted-snapshot")).hasValueSatisfying(result ->
                        assertThat(result.status()).isEqualTo(PluginLoadStatus.FAILED));
                assertThat(loader.getURLs()).isEmpty();
                assertThat(loader.findResource(RESOURCE_NAME)).isNull();
                assertThat(registeredMixins).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies that a pending untrusted archive changed during the approved retry is not attached.
     *
     * @throws Exception if fixtures or archive operations fail
     */
    @Test
    @DisplayName("Should fail an untrusted archive changed during the retried evaluation")
    void shouldRejectUntrustedArchiveChangedDuringSecondEvaluation() throws Exception {
        Path pluginsDirectory = tempRoot.resolve("plugins");
        Path archive = writePluginJar(tempRoot.resolve("pending-snapshot.jar"),
                "pending-snapshot", "mixins: [regression.SnapshotMixin]");
        String expectedHash = sha256(archive);
        LoaderConfig config = config(pluginsDirectory);
        List<String> hashes = new ArrayList<>();
        List<String> events = new ArrayList<>();
        List<String> registeredMixins = new ArrayList<>();
        PluginApprovalGate gate = new PluginApprovalGate() {
            /**
             * Mirrors the content-bound evaluation for callers using the legacy overload.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @return the status for the current fixture phase
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata) {
                return evaluate(archive, metadata, null);
            }

            /**
             * Keeps the first attempt pending and changes equal-length content during the retry.
             *
             * @param archive discovered fixture archive
             * @param metadata parsed fixture declarations
             * @param sha256 manager-supplied fingerprint of the pending archive
             * @return pending before flushing and approved after replacing archive content
             * @throws IllegalStateException if the fixture archive cannot be rewritten
             */
            @Override
            public Status evaluate(PluginArchive archive, Metadata metadata, String sha256) {
                hashes.add(sha256);
                events.add("evaluate");
                if (hashes.size() == 1) {
                    return Status.PENDING;
                }
                try {
                    replaceStoredResource(archive.file().toPath(), RESOURCE_NAME, REPLACED_VALUE);
                } catch (IOException exception) {
                    throw new IllegalStateException("Cannot replace pending fixture", exception);
                }
                return Status.APPROVED;
            }

            /**
             * Records the pending resolution phase without modifying the archive.
             */
            @Override
            public void flushPending() {
                events.add("flush");
            }
        };
        PluginSource source = () -> List.of(new PluginArchive(
                archive.toFile(),
                "snapshot-mod",
                "Snapshot Mod",
                PluginArchive.SOURCE_MOD,
                Map.of(),
                false
        ));

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            DefaultPluginManager manager = manager(config, loader, registeredMixins::add,
                    new PluginScanner(config, List.of(source)), gate);
            try {
                manager.init();
                manager.loadPlugins();

                assertThat(events).containsExactly("evaluate", "flush", "evaluate");
                assertThat(hashes).containsExactly(expectedHash, expectedHash);
                assertThat(manager.findPlugin("pending-snapshot")).isEmpty();
                assertThat(manager.findLoadResult("pending-snapshot")).hasValueSatisfying(result ->
                        assertThat(result.status()).isEqualTo(PluginLoadStatus.FAILED));
                assertThat(loader.getURLs()).isEmpty();
                assertThat(loader.findResource(RESOURCE_NAME)).isNull();
                assertThat(registeredMixins).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies that a fresh manager reads resources replaced between manager lifecycles.
     *
     * @throws Exception if fixtures or archive operations fail
     */
    @Test
    @DisplayName("Should read fresh archive resources through a new manager after replacement")
    void shouldReadFreshResourcesThroughNewManagerAfterReplacement() throws Exception {
        Path pluginsDirectory = tempRoot.resolve("plugins");
        Path archive = writePluginJar(pluginsDirectory.resolve("snapshot-resource.jar"),
                "snapshot-resource", "");

        try (PluginManagerRegressionFixtures.Session state =
                     PluginManagerRegressionFixtures.session(tempRoot, false)) {
            state.manager.loadPlugins();
            PluginData first = state.manager.findPlugin("snapshot-resource").orElseThrow();

            assertThat(first.readResourceString(RESOURCE_NAME)).contains(ORIGINAL_VALUE);
        }

        replaceStoredResource(archive, RESOURCE_NAME, REPLACED_VALUE);

        try (PluginManagerRegressionFixtures.Session state =
                     PluginManagerRegressionFixtures.session(tempRoot, false)) {
            state.manager.loadPlugins();
            PluginData second = state.manager.findPlugin("snapshot-resource").orElseThrow();

            assertThat(second.hasResource(RESOURCE_NAME)).isTrue();
            assertThat(second.readResourceString(RESOURCE_NAME)).contains(REPLACED_VALUE);
        }
    }

    private static Path writePluginJar(Path archive, String id, String extraManifest) throws IOException {
        StringBuilder manifest = new StringBuilder()
                .append("schema: ").append(Constants.METADATA_SCHEMA).append('\n')
                .append("id: ").append(id).append('\n')
                .append("name: Snapshot Plugin\n")
                .append("version: 1.0.0\n")
                .append("environment: both\n");
        if (!extraManifest.isEmpty()) {
            manifest.append(extraManifest).append('\n');
        }
        writeStoredJar(archive, Map.of(
                Constants.METADATA_NAME, manifest.toString().getBytes(StandardCharsets.UTF_8),
                RESOURCE_NAME, ORIGINAL_VALUE.getBytes(StandardCharsets.UTF_8)
        ));
        return archive;
    }

    private static LoaderConfig config(Path pluginsDirectory) {
        return LoaderConfig.defaults()
                .withPluginsDirectory(pluginsDirectory)
                .withEnvironment(Environment.BOTH);
    }

    private static DefaultPluginManager manager(
            LoaderConfig config,
            KnotClassLoader classLoader,
            MixinRegistrar registrar,
            PluginScanner scanner,
            PluginApprovalGate gate
    ) {
        return new DefaultPluginManager(
                config,
                classLoader,
                new TestGameProvider(),
                new DefaultLoaderProvider(),
                registrar,
                scanner,
                new PluginManifestParser(),
                gate
        );
    }

    private static String sha256(Path archive) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }
}
