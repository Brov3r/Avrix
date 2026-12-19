package com.avrix.plugins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies ordered enumeration, indexed membership and per-access invalidation of archive names.
 */
class PluginResourceCacheIndexTest {
    @TempDir
    private Path root;

    @Test
    void shouldPreserveJarOrderAndExcludeDirectoriesFromMembership() throws IOException {
        Path archive = writeArchive(root.resolve("ordered.jar"),
                List.of("z-last.txt", "folder/", "folder/value.txt", "a-first.txt"));

        List<String> entries = PluginResourceCache.entryNames(archive);

        assertThat(entries).containsExactly("z-last.txt", "folder/value.txt", "a-first.txt");
        for (String entry : entries) {
            assertThat(PluginResourceCache.containsEntry(archive, entry)).isTrue();
        }
        assertThat(PluginResourceCache.containsEntry(archive, "folder/")).isFalse();
        assertThat(PluginResourceCache.containsEntry(archive, "missing.txt")).isFalse();
        assertThatThrownBy(() -> entries.add("unexpected")).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldInvalidateBothMembershipAndOrderedNamesWhenOneAttributeChanges(boolean changeSize) throws IOException {
        Path archive = writeArchive(root.resolve("changed.jar"), List.of("first.txt"));
        List<String> previous = PluginResourceCache.entryNames(archive);
        assertThat(PluginResourceCache.containsEntry(archive, "first.txt")).isTrue();
        FileTime modified = Files.getLastModifiedTime(archive);
        long size = Files.size(archive);
        String replacement = changeSize ? "a-much-longer-name.txt" : "other.txt";

        writeArchive(archive, List.of(replacement));
        if (changeSize) {
            Files.setLastModifiedTime(archive, modified);
            assertThat(Files.size(archive)).isNotEqualTo(size);
            assertThat(Files.getLastModifiedTime(archive)).isEqualTo(modified);
        } else {
            Files.setLastModifiedTime(archive, FileTime.fromMillis(modified.toMillis() + 10_000));
            assertThat(Files.size(archive)).isEqualTo(size);
            assertThat(Files.getLastModifiedTime(archive)).isNotEqualTo(modified);
        }

        assertThat(PluginResourceCache.containsEntry(archive, "first.txt")).isFalse();
        assertThat(PluginResourceCache.containsEntry(archive, replacement)).isTrue();
        assertThat(PluginResourceCache.entryNames(archive)).containsExactly(replacement);
        assertThat(previous).containsExactly("first.txt");
    }

    @Test
    void shouldObserveArchiveRemovalEvenWithWarmNameAndPayloadCaches() throws IOException {
        Path archive = writeArchive(root.resolve("removed.jar"), List.of("first.txt"));
        assertThat(PluginResourceCache.containsEntry(archive, "first.txt")).isTrue();
        assertThat(PluginResourceCache.read(archive, "first.txt")).isPresent();

        Files.delete(archive);

        assertThatThrownBy(() -> PluginResourceCache.containsEntry(archive, "first.txt"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> PluginResourceCache.entryNames(archive)).isInstanceOf(IOException.class);
        assertThat(PluginResourceCache.read(archive, "first.txt")).isEmpty();
    }

    private static Path writeArchive(Path archive, List<String> names) throws IOException {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(archive))) {
            for (String name : names) {
                byte[] bytes = name.endsWith("/") ? new byte[0] : "value".getBytes(StandardCharsets.UTF_8);
                CRC32 checksum = new CRC32();
                checksum.update(bytes);
                JarEntry entry = new JarEntry(name);
                entry.setTime(0);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytes.length);
                entry.setCompressedSize(bytes.length);
                entry.setCrc(checksum.getValue());
                jar.putNextEntry(entry);
                jar.write(bytes);
                jar.closeEntry();
            }
        }
        return archive;
    }
}
