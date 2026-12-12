package com.avrix.provider.zomboid;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies independent owners and compatibility publication within one JVM.
 */
class ZomboidRuntimeMarkerOwnershipTest {
    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldPreserveTheSurvivingOwnerInEitherCloseOrder(boolean closeFirstOwner) throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = cache.resolve("Lua");
        try (var first = new ZomboidRuntimeMarker(); var second = new ZomboidRuntimeMarker()) {
            List<Path> firstResult = first.activate(cache);
            List<String> firstRecords = records(lua);
            List<Path> secondResult = second.activate(cache);
            List<String> bothRecords = records(lua);
            assertThat(firstResult).containsExactly(lua.resolve(ZomboidConstants.RUNTIME_MARKER_NAME));
            assertThat(firstRecords).hasSize(1);
            assertThat(bothRecords).hasSize(2).containsAll(firstRecords);
            assertThat(secondResult).hasSize(1).doesNotContain(firstResult.getFirst());
            assertThat(second.activate(cache)).isEqualTo(secondResult);

            String firstRecord = firstRecords.getFirst();
            String secondRecord = bothRecords.stream().filter(record -> !record.equals(firstRecord))
                    .findFirst().orElseThrow();
            Path firstPrivate = privateMarker(lua, firstRecord);
            Path secondPrivate = privateMarker(lua, secondRecord);
            assertThat(firstPrivate).isRegularFile();
            assertThat(secondPrivate).isRegularFile();

            ZomboidRuntimeMarker closing = closeFirstOwner ? first : second;
            ZomboidRuntimeMarker surviving = closeFirstOwner ? second : first;
            String survivingRecord = closeFirstOwner ? secondRecord : firstRecord;
            Path closedPrivate = closeFirstOwner ? firstPrivate : secondPrivate;
            Path survivingPrivate = closeFirstOwner ? secondPrivate : firstPrivate;
            closing.close();
            closing.close();
            assertThat(closedPrivate).doesNotExist();
            assertThat(survivingPrivate).isRegularFile();
            assertThat(records(lua)).containsExactly(survivingRecord);
            surviving.close();
            assertThat(survivingPrivate).doesNotExist();
            assertThat(lua.resolve(ZomboidConstants.RUNTIME_MARKER_NAME)).doesNotExist();
            assertThat(records(lua)).isEmpty();
        }
    }

    @Test
    void shouldLeaveOtherCachesUntouched() throws Exception {
        Path firstCache = directory.resolve("first");
        Path secondCache = directory.resolve("second");
        try (var first = new ZomboidRuntimeMarker(); var second = new ZomboidRuntimeMarker()) {
            Path firstPath = first.activate(firstCache).getFirst();
            Path secondPath = second.activate(secondCache).getFirst();
            List<String> secondRecords = records(secondCache.resolve("Lua"));
            first.close();
            assertThat(firstPath).doesNotExist();
            assertThat(secondPath).isRegularFile();
            assertThat(records(secondCache.resolve("Lua"))).isEqualTo(secondRecords);
        }
    }

    @Test
    void shouldNotOverwriteOrDeleteAnUnownedLegacyMarker() throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = Files.createDirectories(cache.resolve("Lua"));
        Path legacy = lua.resolve(ZomboidConstants.RUNTIME_MARKER_NAME);
        String original = "00000000000000000001";
        Files.writeString(legacy, original, StandardCharsets.US_ASCII);
        try (var runtime = new ZomboidRuntimeMarker()) {
            assertThat(runtime.activate(cache)).hasSize(1).doesNotContain(legacy);
            assertThat(Files.readString(legacy, StandardCharsets.US_ASCII)).isEqualTo(original);
        }
        assertThat(Files.readString(legacy, StandardCharsets.US_ASCII)).isEqualTo(original);
    }

    @Test
    void shouldNotRemoveANewLegacyOwnerWhenPruningAnOldRegistration() throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = cache.resolve("Lua");
        String staleRecord;
        try (var oldOwner = new ZomboidRuntimeMarker()) {
            assertThat(oldOwner.activate(cache)).hasSize(1);
            staleRecord = records(lua).getFirst();
        }
        try (var current = new ZomboidRuntimeMarker(); var additional = new ZomboidRuntimeMarker()) {
            Path legacy = current.activate(cache).getFirst();
            String currentRecord = records(lua).getFirst();
            Path currentPrivate = privateMarker(lua, currentRecord);
            Files.writeString(lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME),
                    ZomboidRuntimeMarker.REGISTRY_HEADER + "\n" + staleRecord + "\n" + currentRecord + "\nEND\n",
                    StandardCharsets.US_ASCII);
            assertThat(additional.activate(cache)).hasSize(1).doesNotContain(legacy);
            assertThat(legacy).isRegularFile();
            assertThat(currentPrivate).isRegularFile();
            assertThat(records(lua)).hasSize(2).contains(currentRecord).doesNotContain(staleRecord);
        }
    }

    @Test
    void shouldNotOverwriteAnInvalidRegistryOrLeaveUnregisteredMarkers() throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = Files.createDirectories(cache.resolve("Lua"));
        Path registry = lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME);
        Files.writeString(registry, "unrecognized registry", StandardCharsets.US_ASCII);
        try (var runtime = new ZomboidRuntimeMarker()) {
            assertThat(runtime.activate(cache)).isEmpty();
        }
        assertThat(Files.readString(registry, StandardCharsets.US_ASCII)).isEqualTo("unrecognized registry");
        try (var files = Files.list(lua)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .noneMatch(name -> name.startsWith(ZomboidRuntimeMarker.OWNER_PREFIX))
                    .doesNotContain(ZomboidConstants.RUNTIME_MARKER_NAME);
        }
    }

    private static List<String> records(Path lua) throws Exception {
        List<String> lines = Files.readAllLines(lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME),
                StandardCharsets.US_ASCII);
        assertThat(lines.getFirst()).isEqualTo(ZomboidRuntimeMarker.REGISTRY_HEADER);
        assertThat(lines.getLast()).isEqualTo("END");
        return lines.subList(1, lines.size() - 1);
    }

    private static Path privateMarker(Path lua, String record) {
        String id = record.split("\\|", -1)[0];
        return lua.resolve(ZomboidRuntimeMarker.OWNER_PREFIX + id + ".marker");
    }
}
