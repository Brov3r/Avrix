package com.avrix.plugins;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static com.avrix.plugins.PluginManagerRegressionFixtures.writeStoredJar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the hard bounds of the static plugin resource cache.
 */
@Isolated("Saves and restores the process-wide payload cache to verify eviction deterministically")
class PluginResourceCacheBoundTest {
    private static final int RESOURCE_COUNT = 140;
    private static final int RESOURCE_BYTES = 1024;
    private static final int MAX_CACHED_RESOURCES = 128;
    private static final int MAX_CACHED_RESOURCE_BYTES = 512 * 1024;
    private Map<Object, byte[]> cache;
    private Map<Object, byte[]> saved;

    @BeforeEach
    void saveCache() throws ReflectiveOperationException {
        cache = resourceCache();
        synchronized (cache) {
            saved = new LinkedHashMap<>(cache);
            cache.clear();
        }
    }

    @AfterEach
    void restoreCache() {
        if (saved != null) {
            synchronized (cache) {
                cache.clear();
                cache.putAll(saved);
            }
        }
    }

    /**
     * Reads more small resources than the cache can hold and verifies LRU eviction keeps the bound.
     *
     * @param tempDir temporary directory for the resource archive
     * @throws Exception if reflection or archive creation fails
     */
    @Test
    void shouldKeepAtMost128SmallResources(@TempDir Path tempDir) throws Exception {
        Path jar = createResourceJar(tempDir.resolve("resources.jar"));

        for (int index = 0; index < MAX_CACHED_RESOURCES; index++) {
            assertThat(PluginResourceCache.read(jar, entryName(index)).orElseThrow())
                    .containsExactly(payload(index, RESOURCE_BYTES));
        }
        assertThat(PluginResourceCache.read(jar, entryName(0)).orElseThrow())
                .containsExactly(payload(0, RESOURCE_BYTES));
        assertThat(PluginResourceCache.read(jar, entryName(MAX_CACHED_RESOURCES)).orElseThrow())
                .containsExactly(payload(MAX_CACHED_RESOURCES, RESOURCE_BYTES));
        synchronized (cache) {
            assertThat(cache).hasSize(MAX_CACHED_RESOURCES);
            assertThat(cache.values()).usingElementComparator(Arrays::compare)
                    .contains(payload(0, RESOURCE_BYTES), payload(MAX_CACHED_RESOURCES, RESOURCE_BYTES))
                    .doesNotContain(payload(1, RESOURCE_BYTES));
        }
        for (int index = MAX_CACHED_RESOURCES + 1; index < RESOURCE_COUNT; index++) {
            assertThat(PluginResourceCache.read(jar, entryName(index)).orElseThrow())
                    .containsExactly(payload(index, RESOURCE_BYTES));
        }
        assertThat(cache).hasSize(MAX_CACHED_RESOURCES);
        assertThat(cache.values()).allSatisfy(bytes -> assertThat(bytes).hasSize(RESOURCE_BYTES));
    }

    @Test
    void shouldCacheBoundaryPayloadButNeverRetainOversizedResource(@TempDir Path tempDir) throws Exception {
        byte[] boundary = payload(7, MAX_CACHED_RESOURCE_BYTES);
        byte[] oversized = payload(8, MAX_CACHED_RESOURCE_BYTES + 1);
        Path jar = tempDir.resolve("large.jar");
        writeStoredJar(jar, Map.of("boundary.bin", boundary, "oversized.bin", oversized));

        assertThat(PluginResourceCache.read(jar, "boundary.bin").orElseThrow()).containsExactly(boundary);
        assertThat(PluginResourceCache.read(jar, "oversized.bin").orElseThrow()).containsExactly(oversized);
        assertThat(PluginResourceCache.read(jar, "oversized.bin").orElseThrow()).containsExactly(oversized);

        assertThat(cache.values()).singleElement().satisfies(bytes -> assertThat(bytes).containsExactly(boundary));
    }

    @Test
    void shouldIsolateArchivesAndReturnIndependentPayloadCopies(@TempDir Path tempDir) throws Exception {
        Path first = tempDir.resolve("first.jar");
        Path second = tempDir.resolve("second.jar");
        byte[] original = payload(1, RESOURCE_BYTES);
        byte[] other = payload(2, RESOURCE_BYTES);
        writeStoredJar(first, Map.of("shared.bin", original));
        writeStoredJar(second, Map.of("shared.bin", other));

        byte[] miss = PluginResourceCache.read(first, "shared.bin").orElseThrow();
        assertThat(miss).containsExactly(original);
        miss[0] = 99;
        byte[] hit = PluginResourceCache.read(first, "shared.bin").orElseThrow();
        assertThat(hit).containsExactly(original).isNotSameAs(miss);
        hit[0] = 98;
        assertThat(PluginResourceCache.read(first, "shared.bin").orElseThrow()).containsExactly(original);
        assertThat(PluginResourceCache.read(second, "shared.bin").orElseThrow()).containsExactly(other);
        assertThat(cache).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldInvalidatePayloadWhenSizeOrTimestampChanges(boolean changeSize, @TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("changed.jar");
        byte[] original = "ORIGINAL".getBytes(StandardCharsets.UTF_8);
        writeStoredJar(jar, Map.of("value.txt", original));
        assertThat(PluginResourceCache.read(jar, "value.txt").orElseThrow()).containsExactly(original);
        long size = Files.size(jar);
        FileTime modified = Files.getLastModifiedTime(jar);
        byte[] replacement = (changeSize ? "LONGER_REPLACEMENT" : "REPLACED").getBytes(StandardCharsets.UTF_8);

        writeStoredJar(jar, Map.of("value.txt", replacement));
        Files.setLastModifiedTime(jar, changeSize ? modified : FileTime.fromMillis(modified.toMillis() + 10_000));
        if (changeSize) {
            assertThat(Files.size(jar)).isNotEqualTo(size);
            assertThat(Files.getLastModifiedTime(jar)).isEqualTo(modified);
        } else {
            assertThat(Files.size(jar)).isEqualTo(size);
            assertThat(Files.getLastModifiedTime(jar)).isNotEqualTo(modified);
        }

        assertThat(PluginResourceCache.read(jar, "value.txt").orElseThrow()).containsExactly(replacement);
    }

    private static Path createResourceJar(Path path) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            for (int index = 0; index < RESOURCE_COUNT; index++) {
                JarEntry entry = new JarEntry(entryName(index));
                jar.putNextEntry(entry);
                jar.write(payload(index, RESOURCE_BYTES));
                jar.closeEntry();
            }
        }
        return path;
    }

    private static String entryName(int index) {
        return "assets/resource-" + index + ".bin";
    }

    private static byte[] payload(int value, int size) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, byte[]> resourceCache() throws ReflectiveOperationException {
        Field field = PluginResourceCache.class.getDeclaredField("RESOURCE_CACHE");
        field.setAccessible(true);
        return (Map<Object, byte[]>) field.get(null);
    }
}
