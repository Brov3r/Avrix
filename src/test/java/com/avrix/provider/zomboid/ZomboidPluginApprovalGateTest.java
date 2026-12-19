package com.avrix.provider.zomboid;

import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalDecision;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import com.avrix.provider.zomboid.approval.ZomboidApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidApprovalResponse;
import com.avrix.provider.zomboid.approval.ZomboidConsoleApprovalFrontend;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ZomboidPluginApprovalGate}.
 */
@DisplayName("ZomboidPluginApprovalGate Unit Tests")
class ZomboidPluginApprovalGateTest {

    @TempDir
    private Path tempDir;

    private Path configRoot;
    private Path pluginJar;
    private Path approvalsFile;

    @BeforeEach
    void setUp() throws IOException {
        configRoot = tempDir.resolve(".avrix");
        pluginJar = tempDir.resolve("plugin.jar");
        Files.writeString(pluginJar, "initial-content");
        approvalsFile = configRoot.resolve("plugin-approvals.txt");
    }

    @Test
    @DisplayName("Should show one pending batch and load the archive after allow")
    void shouldLoadAfterAllow() throws IOException {
        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(true, batch)
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(batch.get()).hasSize(1);
        String hash = batch.get().get(0).sha256();
        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(approvalsFile).isRegularFile();
        assertThat(Files.readString(approvalsFile)).contains(hash, "\ttrue\t");
    }

    @Test
    @DisplayName("Should keep prompt policy on a server when the frontend is interactive")
    void shouldKeepPromptOnServerForInteractiveFrontend() {
        ZomboidPluginApprovalGate service = service(
                Environment.SERVER,
                "prompt",
                new ZomboidApprovalFrontend() {
                    /**
                     * Approves the complete interactive server batch without persisting it.
                     *
                     * @param pending archives awaiting approval
                     * @return session-only allow decisions for the supplied batch
                     */
                    @Override
                    public ZomboidApprovalResponse request(List<ZomboidApprovalEntry> pending) {
                        return new ZomboidApprovalResponse(false, decisions(pending, true));
                    }

                    /**
                     * Keeps the explicitly configured server prompt policy active.
                     *
                     * @return always {@code true}
                     */
                    @Override
                    public boolean supportsInteractivePrompt() {
                        return true;
                    }
                }
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should check direct frontend interactivity once during construction")
    void shouldCheckDirectFrontendInteractivityOnce() throws IOException {
        Path secondJar = tempDir.resolve("second.jar");
        Files.writeString(secondJar, "second-content");
        AtomicInteger supportsCalls = new AtomicInteger();
        AtomicInteger requests = new AtomicInteger();
        ZomboidApprovalFrontend frontend = new ZomboidApprovalFrontend() {
            /**
             * Approves the batch without persisting it.
             *
             * @param pending archives awaiting approval
             * @return session-only allow decisions for the batch
             */
            @Override
            public ZomboidApprovalResponse request(List<ZomboidApprovalEntry> pending) {
                requests.incrementAndGet();
                return new ZomboidApprovalResponse(false, decisions(pending, true));
            }

            /**
             * Counts interactivity checks performed by the gate.
             *
             * @return always {@code true} after the first check
             */
            @Override
            public boolean supportsInteractivePrompt() {
                return supportsCalls.incrementAndGet() > 0;
            }
        };
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.SERVER,
                "prompt",
                frontend
        );

        assertThat(supportsCalls).hasValue(1);
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        assertThat(gate.evaluate(archive(secondJar, "test-mod"), metadata("second-plugin")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        assertThat(supportsCalls).hasValue(1);

        gate.flushPending();
        assertThat(requests).hasValue(1);
        assertThat(supportsCalls).hasValue(1);
    }

    @Test
    @DisplayName("Should create the store only inside the .avrix directory")
    void shouldUseOnlyTheConfiguredStoreFile() {
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(true, new AtomicReference<>())
        );

        service.evaluate(archive(), metadata());
        service.flushPending();

        assertThat(approvalsFile).isRegularFile();
        assertThat(tempDir.resolve("avrix/plugin-approvals.txt")).doesNotExist();
    }

    @Test
    @DisplayName("Should skip an archive when the frontend returns no decisions")
    void shouldSkipWhenFrontendCancels() {
        var calls = new AtomicInteger();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                pending -> {
                    calls.incrementAndGet();
                    return new ZomboidApprovalResponse(false, List.of());
                }
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();
        assertThat(calls).hasValue(1);
        assertThat(approvalsFile).doesNotExist();
    }

    @Test
    @DisplayName("Should persist an explicit denial and block the archive")
    void shouldPersistDenial() throws IOException {
        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidPluginApprovalGate service = service(Environment.CLIENT, "prompt", pending -> {
            batch.set(List.copyOf(pending));
            return new ZomboidApprovalResponse(true, decisions(pending, false));
        });

        service.evaluate(archive(), metadata());
        service.flushPending();

        String hash = batch.get().get(0).sha256();
        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
        assertThat(Files.readString(approvalsFile)).contains(hash, "\tfalse\t");
    }

    @Test
    @DisplayName("Should include the source mod author and id in the pending entry")
    void shouldIncludeModAuthorAndId() {
        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(false, batch)
        );

        PluginArchive archive = new PluginArchive(
                pluginJar.toFile(),
                "test-mod",
                "Test Mod",
                PluginArchive.SOURCE_WORKSHOP,
                Map.of(PluginArchive.ATTRIBUTE_AUTHOR, "Mod Author", PluginArchive.ATTRIBUTE_WORKSHOP_ID, "123"),
                false
        );

        service.evaluate(archive, metadata());
        service.flushPending();

        assertThat(batch.get()).hasSize(1);
        assertThat(batch.get().get(0).modId()).isEqualTo("test-mod");
        assertThat(batch.get().get(0).modAuthor()).isEqualTo("Mod Author");
    }

    @Test
    @DisplayName("Should pass sanitized metadata and source text to the approval console")
    void shouldSanitizeApprovalEntryAndConsoleOutput() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend console = new ZomboidConsoleApprovalFrontend(
                new BufferedReader(new StringReader("n\nn\n")),
                new PrintWriter(output, true),
                5
        );
        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidApprovalFrontend recordingConsole = pending -> {
            batch.set(List.copyOf(pending));
            return console.request(pending);
        };
        ZomboidPluginApprovalGate service = service(Environment.CLIENT, "prompt", recordingConsole);

        Metadata metadata = new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id("sanitized-plugin")
                .name("Evil\u0000\r\nName\u202E\u001B")
                .version("1.0.0")
                .authors("Bad\nAuthor")
                .build();
        PluginArchive archive = new PluginArchive(
                pluginJar.toFile(),
                "test-mod",
                "Sou\u0000rce\r\nName",
                PluginArchive.SOURCE_MOD,
                Map.of(PluginArchive.ATTRIBUTE_AUTHOR, "Mod\u001BAuthor\r\n"),
                false
        );

        assertThat(service.evaluate(archive, metadata)).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(batch.get()).hasSize(1);
        ZomboidApprovalEntry entry = batch.get().get(0);
        assertThat(entry.displayName()).isEqualTo("Evil Name");
        assertThat(entry.modAuthor()).isEqualTo("Mod Author");
        assertThat(entry.sourceName()).isEqualTo("Sou rce Name");
        assertThat(entry.modId()).isEqualTo("test-mod");
        assertThat(entry.pluginId()).isEqualTo("sanitized-plugin");

        String consoleText = output.toString().replace("\r\n", "\n");
        assertThat(consoleText).contains("Evil Name", "Mod Author", "Sou rce Name");
        assertThat(consoleText).doesNotContain("\u0000", "\u001B", "\u202E", "\r");
    }

    @Test
    @DisplayName("Should keep a non-persisted decision for the current gate only")
    void shouldKeepSessionOnlyDecision() {
        ZomboidPluginApprovalGate firstRun = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(false, new AtomicReference<>())
        );
        firstRun.evaluate(archive(), metadata());
        firstRun.flushPending();

        assertThat(firstRun.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(approvalsFile).doesNotExist();

        ZomboidPluginApprovalGate secondRun = service(
                Environment.CLIENT,
                "prompt",
                ZomboidApprovalFrontend.denyAll()
        );
        assertThat(secondRun.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
    }

    @Test
    @DisplayName("Should deny unknown plugins under deny-new without calling the frontend")
    void shouldDenyUnknownUnderDenyNew() {
        AtomicBoolean called = new AtomicBoolean();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "deny-new",
                pending -> {
                    called.set(true);
                    return new ZomboidApprovalResponse(false, List.of());
                }
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
        service.flushPending();

        assertThat(called).isFalse();
        assertThat(approvalsFile).doesNotExist();
    }

    @Test
    @DisplayName("Should load everything under allow-all without persisting")
    void shouldAllowAll() {
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "allow-all",
                ZomboidApprovalFrontend.denyAll()
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(approvalsFile).doesNotExist();
    }

    @Test
    @DisplayName("Should bypass approval for trusted plugins-directory archives")
    void shouldTrustPluginsDirectoryArchives() {
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                ZomboidApprovalFrontend.denyAll()
        );
        PluginArchive trusted = PluginArchive.trusted(pluginJar.toFile());

        assertThat(service.evaluate(trusted, metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should leave the store untouched for an empty flush and trusted archives")
    void shouldLeaveStoreUntouchedForEmptyFlushAndTrustedArchive() {
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                ZomboidApprovalFrontend.denyAll()
        );

        service.flushPending();
        assertThat(service.evaluate(PluginArchive.trusted(pluginJar.toFile()), metadata()))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(configRoot).doesNotExist();
    }

    @Test
    @DisplayName("Should resolve the lazy frontend once for the pending batch")
    void shouldResolveLazyFrontendOnceForPendingBatch() throws IOException {
        Path secondJar = tempDir.resolve("second.jar");
        Files.writeString(secondJar, "second-content");
        AtomicInteger frontendCreations = new AtomicInteger();
        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.CLIENT,
                "prompt",
                () -> {
                    frontendCreations.incrementAndGet();
                    return pending -> {
                        batch.set(List.copyOf(pending));
                        return new ZomboidApprovalResponse(false, decisions(pending, true));
                    };
                },
                false
        );

        gate.flushPending();
        assertThat(gate.evaluate(PluginArchive.trusted(pluginJar.toFile()), metadata()))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        assertThat(gate.evaluate(archive(secondJar, "test-mod"), metadata("second-plugin")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        assertThat(frontendCreations).hasValue(0);

        gate.flushPending();
        assertThat(frontendCreations).hasValue(1);
        assertThat(batch.get()).hasSize(2);
        gate.flushPending();
        assertThat(frontendCreations).hasValue(1);
        assertThat(configRoot).doesNotExist();
    }

    @Test
    @DisplayName("Should honor a stored decision without resolving the lazy frontend")
    void shouldUseStoredDecisionWithoutResolvingLazyFrontend() {
        ZomboidPluginApprovalGate seed = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(true, new AtomicReference<>())
        );
        assertThat(seed.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        seed.flushPending();

        AtomicInteger frontendCreations = new AtomicInteger();
        ZomboidPluginApprovalGate lazy = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.CLIENT,
                "prompt",
                () -> {
                    frontendCreations.incrementAndGet();
                    return ZomboidApprovalFrontend.denyAll();
                },
                false
        );
        assertThat(lazy.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        lazy.flushPending();
        assertThat(frontendCreations).hasValue(0);
    }

    @Test
    @DisplayName("Should deny new archives without resolving the lazy frontend or creating the store")
    void shouldDenyNewWithoutResolvingLazyFrontendOrCreatingStore() {
        AtomicInteger frontendCreations = new AtomicInteger();
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.CLIENT,
                "deny-new",
                () -> {
                    frontendCreations.incrementAndGet();
                    return ZomboidApprovalFrontend.denyAll();
                },
                false
        );

        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
        gate.flushPending();
        assertThat(frontendCreations).hasValue(0);
        assertThat(configRoot).doesNotExist();
    }

    @Test
    @DisplayName("Should not touch disk or resolve the frontend under allow-all")
    void shouldNotTouchDiskOrResolveFrontendUnderAllowAll() {
        AtomicInteger frontendCreations = new AtomicInteger();
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.CLIENT,
                "allow-all",
                () -> {
                    frontendCreations.incrementAndGet();
                    return ZomboidApprovalFrontend.denyAll();
                },
                false
        );

        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        gate.flushPending();
        assertThat(frontendCreations).hasValue(0);
        assertThat(configRoot).doesNotExist();
    }

    @Test
    @DisplayName("Should fall back to deny-new after checking a non-interactive lazy server frontend")
    void shouldFallbackToDenyNewOnServerForNonInteractiveLazyFrontend() {
        AtomicInteger frontendCreations = new AtomicInteger();
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                configRoot,
                Environment.SERVER,
                "prompt",
                () -> {
                    frontendCreations.incrementAndGet();
                    return ZomboidApprovalFrontend.denyAll();
                },
                false
        );

        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
        gate.flushPending();
        assertThat(frontendCreations).hasValue(1);
        assertThat(configRoot).doesNotExist();
    }

    @Test
    @DisplayName("Should require approval again after the archive hash changes")
    void shouldRequireApprovalAfterHashChange() throws IOException {
        AtomicReference<List<ZomboidApprovalEntry>> firstBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate firstRun = service(
                Environment.CLIENT,
                "prompt",
                allowFrontend(true, firstBatch)
        );
        firstRun.evaluate(archive(), metadata());
        firstRun.flushPending();
        String oldHash = firstBatch.get().get(0).sha256();

        Files.writeString(pluginJar, "changed-content");

        AtomicReference<List<ZomboidApprovalEntry>> secondBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate secondRun = service(
                Environment.CLIENT,
                "prompt",
                pending -> {
                    secondBatch.set(List.copyOf(pending));
                    return new ZomboidApprovalResponse(false, List.of());
                }
        );

        assertThat(secondRun.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        secondRun.flushPending();
        assertThat(secondBatch.get()).hasSize(1);
        assertThat(secondBatch.get().get(0).previousSha256()).isEqualTo(oldHash);
    }

    @Test
    @DisplayName("Should not attribute another plugin's approval to an archive of the same mod")
    void shouldNotReusePreviousHashAcrossPluginsOfOneMod() throws Exception {
        Path alphaJar = tempDir.resolve("alpha.jar");
        Path betaJar = tempDir.resolve("beta.jar");
        Files.writeString(alphaJar, "alpha-v1");
        Files.writeString(betaJar, "beta-v1");

        AtomicReference<List<ZomboidApprovalEntry>> alphaBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate first = service(Environment.CLIENT, "prompt", allowFrontend(true, alphaBatch));
        assertThat(first.evaluate(archive(alphaJar, "shared-mod"), metadata("alpha")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        first.flushPending();
        String alphaHash = alphaBatch.get().get(0).sha256();

        AtomicReference<List<ZomboidApprovalEntry>> betaBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate second = service(Environment.CLIENT, "prompt", allowFrontend(true, betaBatch));
        assertThat(second.evaluate(archive(betaJar, "shared-mod"), metadata("beta")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        second.flushPending();
        assertThat(betaBatch.get()).hasSize(1);
        assertThat(betaBatch.get().get(0).previousSha256()).isEmpty();
        String betaHash = betaBatch.get().get(0).sha256();
        List<String> timestamped = new ArrayList<>();
        for (String line : Files.readAllLines(approvalsFile)) {
            if (line.startsWith("APPROVAL\t")) {
                String[] parts = line.split("\t", -1);
                parts[3] = parts[1].equals(betaHash) ? "2" : "1";
                line = String.join("\t", parts);
            }
            timestamped.add(line);
        }
        // Fixed timestamps make beta strictly newer without relying on wall-clock resolution.
        Files.write(approvalsFile, timestamped);

        Files.writeString(alphaJar, "alpha-v2");
        AtomicReference<List<ZomboidApprovalEntry>> changedBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate third = service(Environment.CLIENT, "prompt", pending -> {
            changedBatch.set(List.copyOf(pending));
            return new ZomboidApprovalResponse(false, List.of());
        });
        assertThat(third.evaluate(archive(alphaJar, "shared-mod"), metadata("alpha")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        third.flushPending();
        assertThat(changedBatch.get()).hasSize(1);
        assertThat(changedBatch.get().get(0).previousSha256()).isEqualTo(alphaHash);

        ZomboidPluginApprovalGate reloaded = service(Environment.CLIENT, "deny-new", null);
        assertThat(reloaded.evaluate(archive(betaJar, "shared-mod"), metadata("beta")))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(reloaded.evaluate(archive(alphaJar, "shared-mod"), metadata("alpha"), alphaHash))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(Files.readString(approvalsFile)).contains(alphaHash, betaHash);
    }

    @Test
    @DisplayName("Should load version 2 decisions and not attribute them as a previous plugin version")
    void shouldKeepLegacyDecisionWithoutPluginIdentity() throws Exception {
        Path legacyJar = tempDir.resolve("legacy.jar");
        Files.writeString(legacyJar, "legacy-v1");

        String legacyHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(legacyJar)));
        Files.createDirectories(configRoot);
        // A fixed v2 row must remain independent of the current writer and its plugin-identity column.
        Files.writeString(approvalsFile, "VERSION\t2\n" + String.join("\t",
                "APPROVAL", legacyHash, "true", "1", "bGVnYWN5LW1vZA==", "bW9k", "VGVzdCBNb2Q=", "") + "\n");

        ZomboidPluginApprovalGate legacy = service(Environment.CLIENT, "deny-new", null);
        assertThat(legacy.evaluate(archive(legacyJar, "legacy-mod"), metadata("legacy-plugin")))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);

        Files.writeString(legacyJar, "legacy-v2");
        AtomicReference<List<ZomboidApprovalEntry>> changedBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate updated = service(Environment.CLIENT, "prompt", allowFrontend(true, changedBatch));
        assertThat(updated.evaluate(archive(legacyJar, "legacy-mod"), metadata("legacy-plugin")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        updated.flushPending();
        assertThat(changedBatch.get()).hasSize(1);
        assertThat(changedBatch.get().get(0).previousSha256()).isEmpty();
        String updatedHash = changedBatch.get().get(0).sha256();

        assertThat(Files.readString(approvalsFile)).contains(legacyHash, updatedHash);

        ZomboidPluginApprovalGate reloaded = service(Environment.CLIENT, "deny-new", null);
        assertThat(reloaded.evaluate(archive(legacyJar, "legacy-mod"), metadata("legacy-plugin"), legacyHash))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(reloaded.evaluate(archive(legacyJar, "legacy-mod"), metadata("legacy-plugin")))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should treat prompt as deny-new on a dedicated server")
    void shouldFallbackToDenyNewOnServer() {
        ZomboidPluginApprovalGate service = service(
                Environment.SERVER,
                "prompt",
                ZomboidApprovalFrontend.denyAll()
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.DENIED);
    }

    @Test
    @DisplayName("Should keep decisions session-only when the store is unavailable")
    void shouldKeepSessionOnlyWhenStoreIsUnavailable() throws IOException {
        Path blocked = tempDir.resolve("config-as-file");
        Files.writeString(blocked, "not a directory");

        ZomboidPluginApprovalGate service = new ZomboidPluginApprovalGate(
                blocked,
                Environment.CLIENT,
                "prompt",
                allowFrontend(true, new AtomicReference<>())
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(blocked).isRegularFile();
    }

    @Test
    void shouldPersistAllRequestedDecisionsAfterDirectoryRecovery() throws IOException {
        Files.writeString(configRoot, "blocked");
        Path second = Files.writeString(tempDir.resolve("second.jar"), "second");
        var gate = service(Environment.CLIENT, "prompt", allowFrontend(true, new AtomicReference<>()));
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        gate.flushPending();
        assertThat(gate.evaluate(archive(second, "other"), metadata("second")))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        gate.flushPending();
        Files.move(configRoot, tempDir.resolve("backup"));
        gate.flushPending();

        var reloaded = service(Environment.CLIENT, "deny-new", null);
        assertThat(reloaded.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(reloaded.evaluate(archive(second, "other"), metadata("second")))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should retry an unsaved decision after a temporary store failure even with nothing pending")
    void shouldRetryUnsavedDecisionWhenPendingIsEmpty() throws IOException {
        Path otherJar = tempDir.resolve("other.jar");
        Files.writeString(otherJar, "other-content");
        Metadata otherMetadata = metadata("other-plugin");

        AtomicReference<List<ZomboidApprovalEntry>> seedBatch = new AtomicReference<>();
        ZomboidPluginApprovalGate seed = service(Environment.CLIENT, "prompt", allowFrontend(true, seedBatch));
        assertThat(seed.evaluate(archive(otherJar, "test-mod"), otherMetadata))
                .isEqualTo(PluginApprovalGate.Status.PENDING);
        seed.flushPending();
        String otherHash = seedBatch.get().get(0).sha256();
        assertThat(approvalsFile).isRegularFile();

        // Make the store temporarily unwritable while keeping the approvals already on disk.
        Path backup = tempDir.resolve("plugin-approvals.backup");
        Files.move(approvalsFile, backup);
        Files.createDirectory(approvalsFile);

        AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
        ZomboidPluginApprovalGate gate = service(Environment.CLIENT, "prompt", allowFrontend(true, batch));
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        gate.flushPending();
        String hash = batch.get().get(0).sha256();
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(approvalsFile).isDirectory();

        // The store recovers; this flush has no pending archives and must still persist the queued decision.
        Files.delete(approvalsFile);
        Files.move(backup, approvalsFile);
        gate.flushPending();

        assertThat(approvalsFile).isRegularFile();
        assertThat(Files.readString(approvalsFile)).contains(otherHash, hash);

        ZomboidPluginApprovalGate reloaded = service(Environment.CLIENT, "deny-new", null);
        assertThat(reloaded.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.APPROVED);
        assertThat(reloaded.evaluate(archive(otherJar, "test-mod"), otherMetadata))
                .isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should reject decisions for hashes outside the pending batch")
    void shouldRejectUnknownDecision() {
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                pending -> new ZomboidApprovalResponse(
                        false,
                        List.of(new ZomboidApprovalDecision("f".repeat(64), true))
                )
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should reject a mixed response atomically before remembering any valid decision")
    void shouldRejectEntireInvalidDecisionBatch(boolean duplicate) {
        var knownHash = new AtomicReference<String>();
        ZomboidPluginApprovalGate gate = service(Environment.CLIENT, "prompt", pending -> {
            String hash = pending.getFirst().sha256();
            knownHash.set(hash);
            return new ZomboidApprovalResponse(true, List.of(
                    new ZomboidApprovalDecision(hash, true),
                    new ZomboidApprovalDecision(duplicate ? hash : "f".repeat(64), false)));
        });
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);

        gate.flushPending();

        assertThat(knownHash.get()).matches("[0-9a-f]{64}").isNotEqualTo("f".repeat(64));
        assertThat(gate.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        assertThat(approvalsFile).doesNotExist();
        ZomboidPluginApprovalGate reloaded = service(Environment.CLIENT, "deny-new", null);
        assertThat(reloaded.evaluate(archive(), metadata(), knownHash.get()))
                .isEqualTo(PluginApprovalGate.Status.DENIED);
        assertThat(reloaded.evaluate(archive(), metadata(), "f".repeat(64)))
                .isEqualTo(PluginApprovalGate.Status.DENIED);
    }

    @Test
    @DisplayName("Should fail closed when the frontend throws")
    void shouldFailClosedWhenFrontendThrows() {
        var calls = new AtomicInteger();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                pending -> {
                    calls.incrementAndGet();
                    throw new IOException("frontend failed");
                }
        );

        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();
        assertThat(service.evaluate(archive(), metadata())).isEqualTo(PluginApprovalGate.Status.PENDING);
        service.flushPending();
        assertThat(calls).hasValue(1);
        assertThat(approvalsFile).doesNotExist();
    }

    @Test
    @DisplayName("Should not call the frontend when nothing is pending")
    void shouldNotCallFrontendWithoutPending() {
        AtomicBoolean called = new AtomicBoolean();
        ZomboidPluginApprovalGate service = service(
                Environment.CLIENT,
                "prompt",
                pending -> {
                    called.set(true);
                    return new ZomboidApprovalResponse(false, List.of());
                }
        );

        service.flushPending();

        assertThat(called).isFalse();
    }

    @Test
    @DisplayName("Should expose schema 2 effective mixins for client, server, and both plugin environments")
    void shouldExposeEffectiveMixinsForActiveSide() throws IOException {
        List<String> commonMixins = List.of("test.mixin.CommonMixin");
        List<String> clientMixins = List.of("test.mixin.ClientMixin");
        List<String> serverMixins = List.of("test.mixin.ServerMixin");

        for (Environment active : List.of(Environment.CLIENT, Environment.SERVER)) {
            for (Environment pluginEnvironment : List.of(Environment.CLIENT, Environment.SERVER, Environment.BOTH)) {
                Path jar = tempDir.resolve("mixins-" + active + "-" + pluginEnvironment + ".jar");
                Files.writeString(jar, active + "-" + pluginEnvironment);

                AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
                ZomboidPluginApprovalGate gate = service(active, "prompt", interactiveAllowFrontend(false, batch));
                Metadata metadata = schema2Metadata(
                        "plugin-" + environmentId(active) + "-" + environmentId(pluginEnvironment),
                        pluginEnvironment,
                        commonMixins,
                        clientMixins,
                        serverMixins
                );

                assertThat(gate.evaluate(archive(jar, "test-mod"), metadata))
                        .isEqualTo(PluginApprovalGate.Status.PENDING);
                gate.flushPending();

                assertThat(batch.get()).hasSize(1);
                List<String> visibleMixins = batch.get().get(0).mixinClasses();
                assertThat(visibleMixins).isEqualTo(metadata.mixinsFor(active));
                assertThat(visibleMixins).containsAll(commonMixins);
                if (active == Environment.CLIENT) {
                    assertThat(visibleMixins).containsAll(clientMixins);
                    assertThat(visibleMixins).doesNotContainAnyElementsOf(serverMixins);
                } else {
                    assertThat(visibleMixins).containsAll(serverMixins);
                    assertThat(visibleMixins).doesNotContainAnyElementsOf(clientMixins);
                }
            }
        }
    }

    @Test
    @DisplayName("Should not inspect declarations of the side opposite to the active environment")
    void shouldNotInspectOppositeSide() throws IOException {
        record Case(Environment active, List<String> clientMixins, List<String> serverMixins,
                    List<String> excludedMixins) {
        }
        List<Case> cases = List.of(
                new Case(Environment.CLIENT, List.of(), List.of("test.mixin.ServerMixin"),
                        List.of("test.mixin.ServerMixin")),
                new Case(Environment.SERVER, List.of("test.mixin.ClientMixin"), List.of(),
                        List.of("test.mixin.ClientMixin"))
        );

        for (Case testCase : cases) {
            Path jar = tempDir.resolve("opposite-" + testCase.active() + ".jar");
            Files.writeString(jar, "opposite-side-content");

            AtomicReference<List<ZomboidApprovalEntry>> batch = new AtomicReference<>();
            ZomboidPluginApprovalGate gate = service(
                    testCase.active(),
                    "prompt",
                    interactiveAllowFrontend(false, batch)
            );
            Metadata metadata = schema2Metadata(
                    "opposite-" + environmentId(testCase.active()),
                    Environment.BOTH,
                    List.of(),
                    testCase.clientMixins(),
                    testCase.serverMixins()
            );

            assertThat(gate.evaluate(archive(jar, "test-mod"), metadata))
                    .isEqualTo(PluginApprovalGate.Status.PENDING);
            gate.flushPending();

            ZomboidApprovalEntry entry = batch.get().get(0);
            assertThat(entry.mixinClasses()).isEqualTo(metadata.mixinsFor(testCase.active()));
            assertThat(entry.mixinClasses()).doesNotContainAnyElementsOf(testCase.excludedMixins());
            Environment opposite = testCase.active() == Environment.CLIENT ? Environment.SERVER : Environment.CLIENT;
            assertThat(metadata.mixinsFor(opposite)).containsExactlyElementsOf(testCase.excludedMixins());

            // A missing archive proves the inspector does not open archives without effective mixins.
            Files.delete(jar);
            MixinTargetInspector.Result inspection =
                    MixinTargetInspector.inspect(entry.jarPath(), entry.mixinClasses());
            assertThat(inspection.mixinClasses()).isEmpty();
            assertThat(inspection.targetClasses()).isEmpty();
            assertThat(inspection.issues()).isEmpty();
        }
    }

    private ZomboidPluginApprovalGate service(
            Environment environment,
            String policy,
            ZomboidApprovalFrontend frontend
    ) {
        return new ZomboidPluginApprovalGate(
                configRoot,
                environment,
                policy,
                frontend
        );
    }

    private static ZomboidApprovalFrontend allowFrontend(
            boolean persist,
            AtomicReference<List<ZomboidApprovalEntry>> batch
    ) {
        return pending -> {
            batch.set(List.copyOf(pending));
            return new ZomboidApprovalResponse(persist, decisions(pending, true));
        };
    }

    private static ZomboidApprovalFrontend interactiveAllowFrontend(
            boolean persist,
            AtomicReference<List<ZomboidApprovalEntry>> batch
    ) {
        return new ZomboidApprovalFrontend() {
            /**
             * Captures the pending batch and approves every entry.
             *
             * @param pending archives awaiting approval
             * @return approval response for the captured batch
             */
            @Override
            public ZomboidApprovalResponse request(List<ZomboidApprovalEntry> pending) {
                batch.set(List.copyOf(pending));
                return new ZomboidApprovalResponse(persist, decisions(pending, true));
            }

            /**
             * Reports interactive support so the prompt policy stays active on a dedicated server.
             *
             * @return always {@code true}
             */
            @Override
            public boolean supportsInteractivePrompt() {
                return true;
            }
        };
    }

    private static List<ZomboidApprovalDecision> decisions(List<ZomboidApprovalEntry> entries, boolean allow) {
        List<ZomboidApprovalDecision> decisions = new ArrayList<>(entries.size());
        for (ZomboidApprovalEntry entry : entries) {
            decisions.add(new ZomboidApprovalDecision(entry.sha256(), allow));
        }
        return decisions;
    }

    private PluginArchive archive() {
        return archive(pluginJar, "test-mod");
    }

    private static PluginArchive archive(Path jar, String modId) {
        return new PluginArchive(
                jar.toFile(),
                modId,
                "Test Mod",
                PluginArchive.SOURCE_MOD,
                null,
                false
        );
    }

    private Metadata metadata() {
        return metadata("test-plugin");
    }

    private static Metadata metadata(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name("Test Plugin")
                .version("1.0.0")
                .environment(Environment.BOTH)
                .build();
    }

    private static String environmentId(Environment environment) {
        return environment.name().toLowerCase(Locale.ROOT);
    }

    private static Metadata schema2Metadata(
            String id,
            Environment environment,
            List<String> commonMixins,
            List<String> clientMixins,
            List<String> serverMixins
    ) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA_2)
                .id(id)
                .name("Test Plugin")
                .version("1.0.0")
                .environment(environment)
                .mixins(commonMixins)
                .clientMixins(clientMixins)
                .serverMixins(serverMixins)
                .build();
    }
}
