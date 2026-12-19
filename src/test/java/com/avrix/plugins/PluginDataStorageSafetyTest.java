package com.avrix.plugins;

import com.avrix.core.Metadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that lazy directory access rejects aliases and resource URIs remain externally usable.
 */
class PluginDataStorageSafetyTest {
    @TempDir
    private Path tempDir;

    @Test
    void shouldRejectOrdinaryDirectoryLinkToAnotherPlugin() throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("plugins"));
        Path other = Files.createDirectory(root.resolve("other"));
        Path link = root.resolve("linked");
        createDirectoryLink(link, other);
        try {
            PluginData plugin = plugin(root.resolve("linked.jar"), "linked", link);

            assertThatThrownBy(plugin::getDataDirectory)
                    .isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining("linked");
            assertThat(other.resolve("state.txt")).doesNotExist();
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void shouldRejectIsolatedNamespaceLinkBeforeCreatingPluginDirectory() throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("plugins"));
        Path other = Files.createDirectory(root.resolve("other"));
        Path mapped = PluginDataDirectories.resolve(root, "alpha.", ".jar");
        Path link = mapped.getParent();
        createDirectoryLink(link, other);
        try {
            PluginData plugin = plugin(root.resolve("source.jar"), "alpha.", mapped);

            assertThatThrownBy(plugin::getDataDirectory)
                    .isInstanceOf(UncheckedIOException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThat(other.resolve(mapped.getFileName())).doesNotExist();
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void shouldRejectMappedLeafLinkEvenWhenItStaysInsideNamespace() throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("plugins"));
        Path first = PluginDataDirectories.resolve(root, "alpha.", ".jar");
        Path second = PluginDataDirectories.resolve(root, "alpha..", ".jar");
        Files.createDirectories(first);
        createDirectoryLink(second, first);
        try {
            PluginData plugin = plugin(root.resolve("source.jar"), "alpha..", second);

            assertThatThrownBy(plugin::getDataDirectory).isInstanceOf(UncheckedIOException.class);
            try (Stream<Path> entries = Files.list(first)) {
                assertThat(entries.toList()).isEmpty();
            }
        } finally {
            Files.delete(second);
        }
    }

    @Test
    void shouldRevalidateDirectoryAfterPreviousSuccessfulAccess() throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("plugins"));
        Path mapped = PluginDataDirectories.resolve(root, "alpha.", ".jar");
        PluginData plugin = plugin(root.resolve("source.jar"), "alpha.", mapped);
        assertThat(plugin.getDataDirectory()).contains(mapped);
        Files.delete(mapped);
        Path other = Files.createDirectory(root.resolve("other"));
        createDirectoryLink(mapped, other);
        try {
            assertThatThrownBy(plugin::getDataDirectory).isInstanceOf(UncheckedIOException.class);
        } finally {
            Files.delete(mapped);
        }
    }

    @Test
    void shouldOpenResourceUriWithBangAndOtherEscapedCharactersAndReleaseArchive() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("mods!").resolve("space кириллица #%!"));
        Path archive = root.resolve("plugin! #%.jar");
        String entryName = "assets!/value #%.txt";
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry(entryName));
            output.write("RESOURCE".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        PluginData plugin = new PluginData(archive, null, null, metadata("resource-test"));
        URI uri = plugin.getResourceURI(entryName).orElseThrow();
        URLConnection connection = uri.toURL().openConnection();
        connection.setUseCaches(false);

        try (InputStream input = connection.getInputStream()) {
            assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("RESOURCE");
        }

        Path moved = root.resolve("moved.jar");
        Files.move(archive, moved);
        assertThat(moved).isRegularFile();
    }

    private PluginData plugin(Path archive, String id, Path directory) throws IOException {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            // A physical archive makes lazy storage applicable without loading any plugin code.
            output.finish();
        }
        return new PluginData(archive, null, null, null, metadata(id), directory);
    }

    private static Metadata metadata(String id) {
        return new Metadata.Builder().id(id).name(id).version("1.0.0").build();
    }

    private void createDirectoryLink(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            Files.createSymbolicLink(link, target);
            return;
        }
        Path output = tempDir.resolve("junction-output.txt");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(new String(Files.readAllBytes(output),
                    Charset.defaultCharset())).isZero();
        } finally {
            process.destroyForcibly();
        }
    }
}
