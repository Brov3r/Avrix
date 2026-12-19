package com.avrix.provider.zomboid;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies complete timestamp snapshots and heartbeat shutdown without timing-based assertions.
 */
class ZomboidRuntimeMarkerPublicationTest {
    @TempDir
    private Path directory;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldKeepAnAlreadyOpenedSnapshotCompleteDuringAtomicReplacement() throws Exception {
        Path marker = directory.resolve("snapshot.marker");
        String original = "00000000000000000001";
        Files.writeString(marker, original, StandardCharsets.US_ASCII);
        try (BufferedReader reader = Files.newBufferedReader(marker, StandardCharsets.US_ASCII)) {
            ZomboidRuntimeMarker.writeTimestamp(marker);
            assertThat(reader.readLine()).isEqualTo(original).matches("[0-9]{20}");
            assertThat(reader.readLine()).isNull();
        }
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII))
                .matches("[0-9]{20}").isNotEqualTo(original);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldKeepAnOpenedRegistrySnapshotCompleteAcrossOwnerPublicationAndRemoval() throws Exception {
        Path cache = directory.resolve("cache");
        Path registry = cache.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME);
        try (var first = new ZomboidRuntimeMarker(); var second = new ZomboidRuntimeMarker()) {
            assertThat(first.activate(cache)).hasSize(1);
            List<String> original = Files.readAllLines(registry, StandardCharsets.US_ASCII);
            assertThat(original).hasSize(3);
            try (BufferedReader reader = Files.newBufferedReader(registry, StandardCharsets.US_ASCII)) {
                assertThat(second.activate(cache)).hasSize(1);
                assertThat(reader.lines().toList()).containsExactlyElementsOf(original);
            }
            List<String> both = Files.readAllLines(registry, StandardCharsets.US_ASCII);
            assertThat(both).hasSize(4);
            assertThat(both.getFirst()).isEqualTo(ZomboidRuntimeMarker.REGISTRY_HEADER);
            assertThat(both.getLast()).isEqualTo("END");
            assertThat(both.subList(1, 3)).contains(original.get(1)).doesNotHaveDuplicates();
            try (BufferedReader reader = Files.newBufferedReader(registry, StandardCharsets.US_ASCII)) {
                first.close();
                assertThat(reader.lines().toList()).containsExactlyElementsOf(both);
            }
            List<String> surviving = Files.readAllLines(registry, StandardCharsets.US_ASCII);
            assertThat(surviving).hasSize(3);
            assertThat(surviving.getFirst()).isEqualTo(ZomboidRuntimeMarker.REGISTRY_HEADER);
            assertThat(surviving.getLast()).isEqualTo("END");
            assertThat(surviving.get(1)).isEqualTo(both.get(2));
        }
    }

    @Test
    void shouldPreserveTheTargetAndCleanTemporaryFilesWhenPublicationFails() throws Exception {
        Path marker = Files.createDirectory(directory.resolve("target"));
        Path sentinel = marker.resolve("sentinel");
        Files.writeString(sentinel, "unchanged");
        assertThatThrownBy(() -> ZomboidRuntimeMarker.writeTimestamp(marker)).isInstanceOf(IOException.class);
        assertThat(Files.readString(sentinel)).isEqualTo("unchanged");
        try (var files = Files.list(directory)) {
            assertThat(files.toList()).containsExactly(marker);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldRefreshCompleteOwnerAndLegacySnapshotsWithoutRecreatingClosedMarkers() throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = cache.resolve("Lua");
        try (var runtime = new ZomboidRuntimeMarker()) {
            Path legacy = runtime.activate(cache).getFirst();
            Path registry = lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME);
            String registryBefore = Files.readString(registry, StandardCharsets.US_ASCII);
            List<String> lines = Files.readAllLines(registry, StandardCharsets.US_ASCII);
            String ownerId = lines.get(1).split("\\|", -1)[0];
            Path owner = lua.resolve(ZomboidRuntimeMarker.OWNER_PREFIX + ownerId + ".marker");
            String sentinel = "00000000000000000001";
            // Serialize against the scheduled heartbeat so it cannot replace the sentinel for a no-op method.
            synchronized (runtime) {
                Files.writeString(legacy, sentinel, StandardCharsets.US_ASCII);
                Files.writeString(owner, sentinel, StandardCharsets.US_ASCII);
                try (BufferedReader legacyReader = Files.newBufferedReader(legacy, StandardCharsets.US_ASCII);
                        BufferedReader ownerReader = Files.newBufferedReader(owner, StandardCharsets.US_ASCII)) {
                    runtime.refreshHeartbeat();
                    assertThat(Files.readString(legacy, StandardCharsets.US_ASCII))
                            .matches("[0-9]{20}").isNotEqualTo(sentinel);
                    assertThat(Files.readString(owner, StandardCharsets.US_ASCII))
                            .matches("[0-9]{20}").isNotEqualTo(sentinel);
                    assertThat(legacyReader.readLine()).isEqualTo(sentinel);
                    assertThat(legacyReader.readLine()).isNull();
                    assertThat(ownerReader.readLine()).isEqualTo(sentinel);
                    assertThat(ownerReader.readLine()).isNull();
                }
            }
            assertThat(Files.readString(registry, StandardCharsets.US_ASCII)).isEqualTo(registryBefore);
            runtime.close();
            runtime.refreshHeartbeat();
            assertThat(legacy).doesNotExist();
            assertThat(owner).doesNotExist();
        }
    }
}
