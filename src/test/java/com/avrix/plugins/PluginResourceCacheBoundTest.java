package com.avrix.plugins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the hard bounds of the static plugin resource cache.
 */
class PluginResourceCacheBoundTest {
    private static final int RESOURCE_COUNT = 140;
    private static final int RESOURCE_BYTES = 1024;
    private static final int MAX_CACHED_RESOURCES = 128;
    private static final int MAX_CACHED_RESOURCE_BYTES = 512 * 1024;

    /**
     * Reads more small resources than the cache can hold and verifies LRU eviction keeps the bound.
     *
     * @param tempDir temporary directory for the resource archive
     * @throws Exception if reflection or archive creation fails
     */
    @Test
    void shouldKeepAtMost128SmallResources(@TempDir Path tempDir) throws Exception {
        Path jar = createResourceJar(tempDir.resolve("resources.jar"));

        for (int index = 0; index < RESOURCE_COUNT; index++) {
            PluginResourceCache.read(jar, entryName(index));
        }

        Map<?, byte[]> cache = resourceCache();
        synchronized (cache) {
            assertThat(cache).hasSize(MAX_CACHED_RESOURCES);
            assertThat(cache.values())
                    .allSatisfy(bytes -> assertThat(bytes.length).isLessThanOrEqualTo(MAX_CACHED_RESOURCE_BYTES));
        }
    }

    private static Path createResourceJar(Path path) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            byte[] payload = new byte[RESOURCE_BYTES];
            for (int index = 0; index < RESOURCE_COUNT; index++) {
                JarEntry entry = new JarEntry(entryName(index));
                jar.putNextEntry(entry);
                jar.write(payload);
                jar.closeEntry();
            }
        }
        return path;
    }

    private static String entryName(int index) {
        return "assets/resource-" + index + ".bin";
    }

    @SuppressWarnings("unchecked")
    private static Map<?, byte[]> resourceCache() throws Exception {
        Field field = PluginResourceCache.class.getDeclaredField("RESOURCE_CACHE");
        field.setAccessible(true);
        return (Map<?, byte[]>) field.get(null);
    }
}
