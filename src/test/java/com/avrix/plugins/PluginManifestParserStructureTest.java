package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies preservation of declared dependencies and validation of singular entrypoint structure.
 */
class PluginManifestParserStructureTest {

    @TempDir
    private Path directory;

    @ParameterizedTest
    @MethodSource("modes")
    void shouldPreserveEveryDependencyInAnAllNullMap(Mode mode) throws IOException {
        Metadata metadata = parse(mode, """
                dependencies:
                  empty:
                  explicit: null
                  tilde: ~
                  uppercase: NULL
                  'null': null
                """);

        assertThat(metadata.dependencies()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "empty", "*",
                "explicit", "*",
                "tilde", "*",
                "uppercase", "*",
                "null", "*"
        ));
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldPreserveNullAndVersionedDependenciesTogether(Mode mode) throws IOException {
        Metadata metadata = parse(mode, """
                dependencies:
                  first: '>=1.2.0'
                  unversioned:
                  wildcard: '*'
                  last: '^2.0.0'
                """);

        assertThat(metadata.dependencies()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "first", ">=1.2.0",
                "unversioned", "*",
                "wildcard", "*",
                "last", "^2.0.0"
        ));
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldPreserveFlowMappingsAndYamlAliases(Mode mode) throws IOException {
        Metadata metadata = parse(mode, """
                description: &empty null
                dependencies: {aliased: *empty, explicit: null, versioned: '>=1.0.0'}
                """);

        assertThat(metadata.dependencies()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "aliased", "*",
                "explicit", "*",
                "versioned", ">=1.0.0"
        ));
        assertThat(metadata.description()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldPreserveNullDependenciesFromMergedMappings(Mode mode) throws IOException {
        Metadata metadata = parse(mode, """
                dependencies:
                  <<: &defaults {base-library: null}
                  versioned: '>=1.0.0'
                """);

        assertThat(metadata.dependencies()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "base-library", "*",
                "versioned", ">=1.0.0"
        ));
    }

    @ParameterizedTest
    @MethodSource("quotedConstraints")
    void shouldNotTreatQuotedNullTokensAsWildcards(Mode mode, String value) {
        assertThatThrownBy(() -> parse(mode, "dependencies:\n  library: " + value + "\n"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Dependency [library]")
                .hasMessageContaining("invalid version constraint");
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldKeepANullDependencySectionOptional(Mode mode) throws IOException {
        assertThat(parse(mode, "dependencies: null\n").dependencies()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldRejectDuplicateYamlKeysEvenWhenTheFirstValueIsNull(Mode mode) {
        assertThatThrownBy(() -> parse(mode, """
                dependencies:
                  library:
                  library: '*'
                """))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("duplicate key")
                .hasMessageContaining(sourcePath(mode).toString());
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldRejectNormalizedDuplicateIdentifiersWithNullValues(Mode mode) {
        assertThatThrownBy(() -> parse(mode, """
                dependencies:
                  library:
                  ' library ': '*'
                """))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Duplicate dependency identifier [library]");
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldValidateIdentifiersOfNullDependencies(Mode mode) {
        assertThatThrownBy(() -> parse(mode, "dependencies:\n  'invalid id': null\n"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Dependency identifier")
                .hasMessageContaining("cannot contain whitespace");
    }

    @ParameterizedTest
    @MethodSource("entrypointCollections")
    void shouldRejectCollectionEntrypointsInsteadOfLoadingALibrary(Mode mode, String value) {
        assertThatThrownBy(() -> parse(mode, "entrypoint: " + value + "\n"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Metadata key [entrypoint] must be a string")
                .hasMessageContaining(sourcePath(mode).toString());
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldStillAcceptScalarEntrypoints(Mode mode) throws IOException {
        Metadata metadata = parse(mode, "entrypoint: ' com.example.Outer$Main '\n");

        assertThat(metadata.entrypoint()).isEqualTo("com.example.Outer$Main");
        assertThat(metadata.mainEntrypoints()).containsExactly("com.example.Outer$Main");
    }

    @ParameterizedTest
    @MethodSource("modes")
    void shouldStillAcceptLibraryOnlyManifests(Mode mode) throws IOException {
        assertThat(parse(mode, "").mainEntrypoints()).isEmpty();
        assertThat(parse(mode, "entrypoint: ''\n").mainEntrypoints()).isEmpty();
        assertThat(parse(mode, "entrypoint: null\n").mainEntrypoints()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{}", "[com.example.Main]", "{main: com.example.Main}"})
    void shouldRejectSchemaOneCollectionEntrypointsFromNodes(String value) throws IOException {
        String yaml = header(1) + "entrypoint: " + value + "\n";
        ConfigurationNode node = YamlConfigurationLoader.builder()
                .source(() -> new BufferedReader(new StringReader(yaml)))
                .build()
                .load();

        assertThatThrownBy(() -> new PluginManifestParser().fromNode(node))
                .isInstanceOf(SerializationException.class)
                .hasMessageContaining("Metadata key [entrypoint] must be a string");
    }

    @Test
    void shouldRetainMissingYamlManifestDiagnostics() {
        Path missing = directory.resolve("missing.yml");

        assertThatThrownBy(() -> new PluginManifestParser().fromYaml(missing))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(missing.toString())
                .hasMessageContaining("Missing required metadata key [schema]");
    }

    @Test
    void shouldRetainYamlSourceInReadFailureDiagnostics() throws IOException {
        Path malformed = directory.resolve("invalid-encoding.yml");
        Files.write(malformed, new byte[]{(byte) 0xC3});

        assertThatThrownBy(() -> new PluginManifestParser().fromYaml(malformed))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(malformed.toString())
                .cause().isNotNull();
    }

    private Metadata parse(Mode mode, String declarations) throws IOException {
        String yaml = header(mode.schema()) + declarations;
        Path path = sourcePath(mode);
        if (mode.source() == Source.YAML) {
            Files.writeString(path, yaml, StandardCharsets.UTF_8);
        } else {
            try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
                jar.putNextEntry(new JarEntry(Constants.METADATA_NAME));
                jar.write(yaml.getBytes(StandardCharsets.UTF_8));
                jar.closeEntry();
            }
        }

        PluginManifestParser parser = new PluginManifestParser(mode.strict());
        return switch (mode.source()) {
            case YAML -> parser.fromYaml(path);
            case JAR -> parser.fromJarFile(path, Constants.METADATA_NAME);
            case LEGACY_JAR -> parser.fromJarFile(path.toFile(), Constants.METADATA_NAME);
            case INDEXED_JAR -> parser.fromJarFileWithClassEntries(path, Constants.METADATA_NAME).metadata();
        };
    }

    private Path sourcePath(Mode mode) {
        return directory.resolve(mode.source() == Source.YAML ? "metadata.yml" : "plugin.jar");
    }

    private static String header(int schema) {
        return """
                schema: %d
                id: structure-test
                name: Structure Test
                version: '1.0.0'
                """.formatted(schema);
    }

    private static Stream<Mode> modes() {
        return Stream.of(1, 2).flatMap(schema -> Stream.of(false, true)
                .flatMap(strict -> Stream.of(Source.values()).map(source -> new Mode(schema, strict, source))));
    }

    private static Stream<Arguments> quotedConstraints() {
        return modes().flatMap(mode -> Stream.of("'null'", "\"null\"", "'~'")
                .map(value -> Arguments.of(mode, value)));
    }

    private static Stream<Arguments> entrypointCollections() {
        return modes().flatMap(mode -> Stream.of("[]", "{}", "[com.example.Main]", "{main: com.example.Main}")
                .map(value -> Arguments.of(mode, value)));
    }

    private record Mode(int schema, boolean strict, Source source) {
    }

    private enum Source {
        /** External UTF-8 YAML manifest. */
        YAML,
        /** Archive parsed through the path-based API. */
        JAR,
        /** Archive parsed through the legacy file-based API. */
        LEGACY_JAR,
        /** Archive parsed while collecting class entries. */
        INDEXED_JAR
    }
}
