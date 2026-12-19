package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies strict UTF-8 decoding for manifests and preservation of valid non-ASCII content.
 */
class PluginManifestParserEncodingTest {

    @TempDir
    private Path directory;

    @ParameterizedTest
    @MethodSource("modes")
    void shouldRejectMalformedUtf8Manifests(Mode mode) throws IOException {
        String prefix = header(mode.schema()) + "description: ";
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] malformed = Arrays.copyOf(prefixBytes, prefixBytes.length + 1);
        malformed[prefixBytes.length] = (byte) 0xC3;
        Path source = writeSource(mode, malformed);

        assertThatThrownBy(() -> parse(mode, source))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(source.toString())
                .cause().isNotNull();
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldPreserveValidUtf8Manifests(Mode mode) throws IOException {
        String yaml = validManifest(mode.schema());
        Path source = writeSource(mode, yaml.getBytes(StandardCharsets.UTF_8));

        Metadata metadata = parse(mode, source);

        assertThat(metadata.schema()).isEqualTo(mode.schema());
        assertThat(metadata.name()).isEqualTo("Плагин 🧩");
        assertThat(metadata.description()).isEqualTo("Описание — проверка UTF-8");
        assertThat(metadata.authors()).containsExactly("Иван");
        if (mode.schema() == Constants.METADATA_SCHEMA) {
            assertThat(metadata.mainEntrypoints()).containsExactly("com.example.Main");
            assertThat(metadata.mixins()).containsExactly("com.example.Mixin");
        } else {
            assertThat(metadata.mainEntrypoints()).containsExactly("com.example.Main");
            assertThat(metadata.clientEntrypoints()).containsExactly("com.example.Client");
            assertThat(metadata.mixins()).containsExactly("com.example.Mixin");
            assertThat(metadata.serverMixins()).containsExactly("com.example.ServerMixin");
        }
    }

    private Path writeSource(Mode mode, byte[] content) throws IOException {
        boolean jar = mode.source() != Source.YAML;
        Path source = directory.resolve(
                "manifest-s%d-%s%s".formatted(mode.schema(), mode.source().name(), jar ? ".jar" : ".yml")
        );
        if (jar) {
            try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(source))) {
                output.putNextEntry(new JarEntry(Constants.METADATA_NAME));
                output.write(content);
                output.closeEntry();
            }
        } else {
            Files.write(source, content);
        }
        return source;
    }

    private Metadata parse(Mode mode, Path source) throws IOException {
        PluginManifestParser parser = new PluginManifestParser(mode.strict());
        return switch (mode.source()) {
            case YAML -> parser.fromYaml(source);
            case JAR -> parser.fromJarFile(source, Constants.METADATA_NAME);
            case LEGACY_JAR -> parser.fromJarFile(source.toFile(), Constants.METADATA_NAME);
            case INDEXED_JAR -> parser.fromJarFileWithClassEntries(source, Constants.METADATA_NAME).metadata();
        };
    }

    private static String header(int schema) {
        return """
                schema: %d
                id: utf8-plugin
                version: 1.0.0
                """.formatted(schema);
    }

    private static String validManifest(int schema) {
        if (schema == Constants.METADATA_SCHEMA) {
            return header(schema) + """
                    name: "Плагин 🧩"
                    description: "Описание — проверка UTF-8"
                    authors: ["Иван"]
                    entrypoint: com.example.Main
                    mixins: [com.example.Mixin]
                    """;
        }
        return header(schema) + """
                name: "Плагин 🧩"
                description: "Описание — проверка UTF-8"
                authors: ["Иван"]
                entrypoints:
                  main: [com.example.Main]
                  client: [com.example.Client]
                mixins:
                  common: [com.example.Mixin]
                  server: [com.example.ServerMixin]
                """;
    }

    private static Stream<Arguments> modes() {
        return Stream.of(1, 2).flatMap(schema -> Stream.of(false, true)
                .flatMap(strict -> Stream.of(Source.values())
                        .map(source -> Arguments.of(new Mode(schema, strict, source)))));
    }

    private record Mode(int schema, boolean strict, Source source) {
    }

    private enum Source {
        /**
         * Standalone YAML manifest read from a file.
         */
        YAML,
        /**
         * Manifest stored in a JAR archive and read through a path-based API.
         */
        JAR,
        /**
         * Manifest stored in a JAR archive and read through the legacy file-based API.
         */
        LEGACY_JAR,
        /**
         * Manifest stored in a JAR archive and read with class entries indexed.
         */
        INDEXED_JAR
    }
}
