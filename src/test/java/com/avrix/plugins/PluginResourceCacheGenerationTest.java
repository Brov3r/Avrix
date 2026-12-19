package com.avrix.plugins;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.replaceStoredResource;
import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies invalidation, path normalization and bounded LRU archive metadata of the resource cache.
 */
@Isolated("Saves and restores process-wide resource cache state to verify bounds and invalidation deterministically")
class PluginResourceCacheGenerationTest {
    private static final int MAX_CACHED_ARCHIVES = 128;
    private static final long FIXED_MODIFIED_MILLIS = 1_700_000_000_000L;

    private Map<Object, Object> resourceCache;
    private Map<Object, Object> indexCache;
    private Map<Object, Object> savedResourceCache;
    private Map<Object, Object> savedIndexCache;

    @BeforeEach
    void snapshotCaches() throws ReflectiveOperationException {
        resourceCache = mapField("RESOURCE_CACHE");
        indexCache = mapField("INDEX_CACHE");
        synchronized (resourceCache) {
            savedResourceCache = new LinkedHashMap<>(resourceCache);
            savedIndexCache = new LinkedHashMap<>(indexCache);
            resourceCache.clear();
            indexCache.clear();
        }
    }

    @AfterEach
    void restoreCaches() {
        if (resourceCache == null) {
            return;
        }
        synchronized (resourceCache) {
            restore(resourceCache, savedResourceCache);
            restore(indexCache, savedIndexCache);
        }
    }

    @Test
    void shouldRefreshPayloadAfterInvalidateWithUnchangedSizeAndTimestamp(@TempDir Path tempDir) throws IOException {
        Path directory = tempDir.resolve("nested");
        Path archive = directory.resolve("payload.jar");
        Path alias = directory.resolve(".").resolve("payload.jar");
        byte[] original = "ORIGINAL".getBytes(StandardCharsets.UTF_8);
        writeStoredJar(archive, Map.of("value.txt", original));
        assertThat(PluginResourceCache.read(alias, "value.txt").orElseThrow()).containsExactly(original);

        replaceStoredResource(archive, "value.txt", "REPLACED");
        assertThat(PluginResourceCache.read(alias, "value.txt").orElseThrow()).containsExactly(original);

        PluginResourceCache.invalidate(archive);
        assertThat(PluginResourceCache.read(archive, "value.txt").orElseThrow())
                .containsExactly("REPLACED".getBytes(StandardCharsets.UTF_8));

        replaceStoredResource(archive, "value.txt", "FINAL!!!");
        PluginResourceCache.invalidate(alias);
        assertThat(PluginResourceCache.read(alias, "value.txt").orElseThrow())
                .containsExactly("FINAL!!!".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void shouldRefreshIndexAfterInvalidateWithUnchangedSizeAndTimestamp(@TempDir Path tempDir) throws IOException {
        Path directory = tempDir.resolve("indexed");
        Path archive = directory.resolve("entries.jar");
        Path alias = directory.resolve(".").resolve("entries.jar");
        writeStoredJar(archive, Map.of("a.txt", "VALUE-1!".getBytes(StandardCharsets.UTF_8)));
        Files.setLastModifiedTime(archive, FileTime.fromMillis(FIXED_MODIFIED_MILLIS));
        long size = Files.size(archive);
        FileTime modified = Files.getLastModifiedTime(archive);
        assertThat(PluginResourceCache.entryNames(alias)).containsExactly("a.txt");
        assertThat(PluginResourceCache.containsEntry(alias, "a.txt")).isTrue();

        writeStoredJar(archive, Map.of("b.txt", "VALUE-2!".getBytes(StandardCharsets.UTF_8)));
        Files.setLastModifiedTime(archive, modified);
        assertThat(Files.size(archive)).isEqualTo(size);
        assertThat(Files.getLastModifiedTime(archive)).isEqualTo(modified);

        PluginResourceCache.invalidate(alias);

        assertThat(PluginResourceCache.entryNames(archive)).containsExactly("b.txt");
        assertThat(PluginResourceCache.containsEntry(archive, "a.txt")).isFalse();
        assertThat(PluginResourceCache.containsEntry(archive, "b.txt")).isTrue();
    }

    @Test
    void shouldBoundArchiveIndexWithLruEviction(@TempDir Path tempDir) throws Exception {
        List<Path> archives = new ArrayList<>();
        for (int index = 0; index < MAX_CACHED_ARCHIVES + 1; index++) {
            Path archive = tempDir.resolve("archive-" + index + ".jar");
            writeStoredJar(archive, Map.of("entry.txt", new byte[]{(byte) index}));
            archives.add(archive);
        }
        for (int index = 0; index < MAX_CACHED_ARCHIVES; index++) {
            assertThat(PluginResourceCache.entryNames(archives.get(index))).containsExactly("entry.txt");
        }
        PluginResourceCache.entryNames(archives.get(0));
        PluginResourceCache.entryNames(archives.get(MAX_CACHED_ARCHIVES));

        synchronized (resourceCache) {
            assertThat(indexCache).hasSize(MAX_CACHED_ARCHIVES);
            assertThat(indexCache).containsKey(normalize(archives.get(0)));
            assertThat(indexCache).containsKey(normalize(archives.get(MAX_CACHED_ARCHIVES)));
            assertThat(indexCache).doesNotContainKey(normalize(archives.get(1)));
        }
    }

    @Test
    void shouldKeepWarmedArchiveDataWhenAnotherArchiveIsInvalidated(@TempDir Path tempDir) throws IOException {
        Path first = tempDir.resolve("first.jar");
        Path second = tempDir.resolve("second.jar");
        writeStoredJar(first, Map.of("value.txt", "ORIGINAL".getBytes(StandardCharsets.UTF_8)));
        writeStoredJar(second, Map.of("old.txt", "SECOND!!".getBytes(StandardCharsets.UTF_8)));
        long secondSize = Files.size(second);
        FileTime secondModified = Files.getLastModifiedTime(second);
        assertThat(PluginResourceCache.entryNames(first)).containsExactly("value.txt");
        assertThat(PluginResourceCache.entryNames(second)).containsExactly("old.txt");
        assertThat(PluginResourceCache.read(first, "value.txt").orElseThrow())
                .containsExactly("ORIGINAL".getBytes(StandardCharsets.UTF_8));
        assertThat(PluginResourceCache.read(second, "old.txt").orElseThrow())
                .containsExactly("SECOND!!".getBytes(StandardCharsets.UTF_8));

        replaceStoredResource(first, "value.txt", "REPLACED");
        writeStoredJar(second, Map.of("new.txt", "CHANGED!".getBytes(StandardCharsets.UTF_8)));
        Files.setLastModifiedTime(second, secondModified);
        assertThat(Files.size(second)).isEqualTo(secondSize);

        PluginResourceCache.invalidate(first);

        assertThat(PluginResourceCache.read(first, "value.txt").orElseThrow())
                .containsExactly("REPLACED".getBytes(StandardCharsets.UTF_8));
        assertThat(PluginResourceCache.entryNames(second)).containsExactly("old.txt");
        assertThat(PluginResourceCache.read(second, "old.txt").orElseThrow())
                .containsExactly("SECOND!!".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void shouldNeverReturnEarlierPayloadWhenTimestampRepeatsAfterObservedChange(@TempDir Path tempDir)
            throws IOException {
        Path archive = tempDir.resolve("generations.jar");
        FileTime firstModified = FileTime.fromMillis(FIXED_MODIFIED_MILLIS);
        FileTime secondModified = FileTime.fromMillis(FIXED_MODIFIED_MILLIS + 10_000L);
        byte[] first = "AAAA".getBytes(StandardCharsets.UTF_8);
        byte[] second = "BBBB".getBytes(StandardCharsets.UTF_8);
        byte[] third = "CCCC".getBytes(StandardCharsets.UTF_8);

        writeStoredJar(archive, Map.of("value.txt", first));
        Files.setLastModifiedTime(archive, firstModified);
        long size = Files.size(archive);
        assertThat(PluginResourceCache.read(archive, "value.txt").orElseThrow()).containsExactly(first);

        writeStoredJar(archive, Map.of("value.txt", second));
        Files.setLastModifiedTime(archive, secondModified);
        assertThat(Files.size(archive)).isEqualTo(size);
        assertThat(PluginResourceCache.read(archive, "value.txt").orElseThrow()).containsExactly(second);

        writeStoredJar(archive, Map.of("value.txt", third));
        Files.setLastModifiedTime(archive, firstModified);
        assertThat(Files.size(archive)).isEqualTo(size);
        assertThat(Files.getLastModifiedTime(archive)).isEqualTo(firstModified);
        assertThat(PluginResourceCache.read(archive, "value.txt").orElseThrow()).containsExactly(third);
    }

    @Test
    void shouldForgetEarlierPayloadWhenIndexObservesArchiveChange(@TempDir Path tempDir) throws IOException {
        Path archive = tempDir.resolve("indexed-generations.jar");
        FileTime firstModified = FileTime.fromMillis(FIXED_MODIFIED_MILLIS);
        FileTime secondModified = FileTime.fromMillis(FIXED_MODIFIED_MILLIS + 10_000L);
        byte[] first = "AAAA".getBytes(StandardCharsets.UTF_8);
        byte[] second = "BBBB".getBytes(StandardCharsets.UTF_8);
        byte[] third = "CCCC".getBytes(StandardCharsets.UTF_8);

        writeStoredJar(archive, Map.of("a.txt", first));
        Files.setLastModifiedTime(archive, firstModified);
        long size = Files.size(archive);
        assertThat(PluginResourceCache.read(archive, "a.txt").orElseThrow()).containsExactly(first);
        assertThat(PluginResourceCache.entryNames(archive)).containsExactly("a.txt");

        writeStoredJar(archive, Map.of("b.txt", second));
        Files.setLastModifiedTime(archive, secondModified);
        assertThat(Files.size(archive)).isEqualTo(size);
        assertThat(PluginResourceCache.entryNames(archive)).containsExactly("b.txt");
        synchronized (resourceCache) {
            assertThat(resourceCache).isEmpty();
        }

        writeStoredJar(archive, Map.of("c.txt", third));
        Files.setLastModifiedTime(archive, firstModified);
        assertThat(Files.size(archive)).isEqualTo(size);
        assertThat(PluginResourceCache.entryNames(archive)).containsExactly("c.txt");
        assertThat(PluginResourceCache.read(archive, "a.txt")).isEmpty();
        assertThat(PluginResourceCache.read(archive, "c.txt").orElseThrow()).containsExactly(third);
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> mapField(String name) throws ReflectiveOperationException {
        Field field = PluginResourceCache.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<Object, Object>) field.get(null);
    }

    private static void restore(Map<Object, Object> target, Map<Object, Object> source) {
        target.clear();
        target.putAll(source);
    }
}
