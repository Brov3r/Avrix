package com.avrix.core;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that deferred classless checks precede publication of later class indexes.
 */
class KnotClassLoaderDeferredClasslessTest {

    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void shouldInspectPendingArchivesOnlyWhenALaterIndexIsAdded(int mode) throws Exception {
        Path first = jar("first.jar", Map.of("first/Probe.class", new byte[]{1}));
        Path pending = directory.resolve("pending.jar");
        Files.writeString(pending, "not yet an archive");
        Path metadata = jar("metadata.jar", Map.of("metadata.yml", new byte[]{2}));
        Path last = jar("last.jar", Map.of("last/Probe.class", new byte[]{3}));

        try (KnotClassLoader loader = loader()) {
            loader.addURL(first.toUri().toURL());
            addPending(loader, pending, mode);
            addPending(loader, metadata, mode);
            assertThat(loader.findIndexedResource("first/Probe.class")).isNotNull();
            assertThat(loader.findIndexedResource("last/Probe.class")).isNull();

            // Replacing an unopened fixture makes eager inspection distinguishable without timing assertions.
            jar("pending.jar", Map.of("metadata.yml", new byte[]{4}));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource("first/Probe.class")).isNotNull();
            assertThat(loader.findIndexedResource("last/Probe.class")).isNotNull();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void shouldVerifyEveryPendingArchiveAndKeepADiscoveredBarrier(int mode) throws Exception {
        String resource = "shadow/Probe.class";
        Path metadata = jar("metadata.jar", Map.of("metadata.yml", new byte[]{1}));
        Path pending = jar("pending.jar", Map.of("metadata.yml", new byte[]{2}));
        Path last = jar("last.jar", Map.of(resource, new byte[]{3}));
        Path tail = jar("tail.jar", Map.of("tail/Probe.class", new byte[]{4}));

        try (KnotClassLoader loader = loader()) {
            addPending(loader, metadata, mode);
            addPending(loader, pending, mode);
            jar("pending.jar", Map.of(resource, new byte[]{5}));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(resource)).isNull();
            URL winner = loader.findResource(resource);
            assertThat(winner).isNotNull();
            var connection = winner.openConnection();
            connection.setUseCaches(false);
            try (var stream = connection.getInputStream()) {
                assertThat(stream.readAllBytes()).containsExactly((byte) 5);
            }

            addPending(loader, jar("later-metadata.jar", Map.of()), mode);
            loader.addURL(tail.toUri().toURL());
            assertThat(loader.findIndexedResource("tail/Probe.class")).isNull();
        }
    }

    private static KnotClassLoader loader() {
        return new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader());
    }

    private static void addPending(KnotClassLoader loader, Path jar, int mode) throws Exception {
        URL url = jar.toUri().toURL();
        switch (mode) {
            case 0 -> loader.addURL(url, false);
            case 1 -> loader.addURL(url, false, List.of());
            case 2 -> loader.addURL(url, false, List.of(), false);
            default -> throw new IllegalArgumentException("Unexpected registration mode: " + mode);
        }
    }

    private Path jar(String file, Map<String, byte[]> entries) throws Exception {
        Path path = directory.resolve(file);
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
        return path;
    }
}
