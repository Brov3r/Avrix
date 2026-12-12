package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import test.support.AvrixTestFixtures;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that duplicate recovery protects one canonical core occurrence without trusting arbitrary same-ID metadata.
 */
class DependencyResolverCoreDuplicateRecoveryTest {

    @ParameterizedTest
    @ValueSource(strings = {"avrix-loader", "core-game"})
    @DisplayName("Equal user copies do not prevent recovery around loader and game core descriptors")
    void shouldKeepRegisteredCoreAndRejectEqualDuplicatesInEitherOrder(String coreId) {
        Metadata core = metadata(coreId);
        Metadata copy = metadata(coreId);
        Metadata consumer = builder("consumer").dependencies(Map.of(coreId, "1.0.0")).build();
        Metadata independent = metadata("independent");

        assertThat(copy).isEqualTo(core).isNotSameAs(core);
        for (List<Metadata> candidates : List.of(
                List.of(copy, independent, consumer, core),
                List.of(core, consumer, independent, copy)
        )) {
            List<PluginLoadResult> failures = new ArrayList<>();
            List<Metadata> result = new DependencyResolver(List.of(core))
                    .resolveAvailable(candidates, failures::add);

            assertThat(result).extracting(Metadata::id).containsExactly("consumer", "independent");
            assertDuplicateFailures(failures, coreId);
        }
    }

    @Test
    @DisplayName("One equal copy stays protected when the registration instance is absent")
    void shouldProtectOnlyOneEqualCopyWithoutRegistrationInstance() {
        Metadata core = metadata("core-x");
        Metadata firstCopy = metadata("core-x");
        Metadata secondCopy = metadata("core-x");
        Metadata consumer = builder("consumer").dependencies(Map.of("core-x", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(firstCopy, secondCopy, consumer), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("consumer");
        assertDuplicateFailures(failures, "core-x");
    }

    @Test
    @DisplayName("Repeated occurrences of the same core reference still retain only one occurrence")
    void shouldRecoverWhenCanonicalReferenceOccursTwice() {
        Metadata core = metadata("core-x");
        Metadata consumer = builder("consumer").dependencies(Map.of("core-x", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(core, consumer, core), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("consumer");
        assertDuplicateFailures(failures, "core-x");
    }

    @Test
    @DisplayName("Core protection survives a later explicit-cycle recovery after an equal duplicate is removed")
    void shouldRetainCoreAcrossDuplicateAndCycleFailures() {
        Metadata core = builder("core-x").loadBefore("bridge").build();
        Metadata copy = builder("core-x").loadBefore("bridge").build();
        Metadata bridge = builder("bridge").loadBefore("core-x").build();
        Metadata consumer = builder("consumer").dependencies(Map.of("core-x", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(copy, bridge, consumer, core), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("consumer");
        assertThat(failures).extracting(PluginLoadResult::pluginId).containsExactly("core-x", "bridge");
        assertThat(failures.getFirst().message()).contains("Duplicate plugin identifier [core-x]");
        assertThat(failures.getLast().message()).contains("Circular nodes: bridge, core-x");
    }

    @Test
    @DisplayName("A different descriptor does not become protected merely by reusing a registered core ID")
    void shouldNotProtectDifferentMetadataByIdentifierAlone() {
        Metadata core = builder("core-x").loadBefore("bridge").build();
        Metadata impostor = builder("core-x").name("Different core").loadBefore("bridge").build();
        Metadata bridge = builder("bridge").loadBefore("core-x").build();
        Metadata consumer = builder("consumer").dependencies(Map.of("core-x", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(impostor, bridge, consumer, metadata("independent")), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("independent");
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactlyInAnyOrder("core-x", "bridge", "consumer");
        assertThat(failures).allSatisfy(failure -> assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED));
    }

    @Test
    @DisplayName("Strict resolution still rejects equal core duplicates instead of silently deduplicating them")
    void shouldKeepStrictDuplicateValidation() {
        Metadata core = metadata("core-x");
        Metadata copy = metadata("core-x");

        assertThatThrownBy(() -> new DependencyResolver(List.of(core), true).resolve(List.of(copy, core)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Duplicate plugin identifier [core-x]");
    }

    @Test
    @DisplayName("Every registered core ID retains one descriptor when multiple equal duplicates are present")
    void shouldRecoverEqualDuplicatesForMultipleCoreIdentifiers() {
        Metadata loader = metadata(Constants.LOADER_ID);
        Metadata game = metadata("core-game");
        Metadata consumer = builder("consumer")
                .dependencies(Map.of(Constants.LOADER_ID, "*", "core-game", "*"))
                .build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of(loader, game))
                .resolveAvailable(List.of(
                        metadata("core-game"), metadata(Constants.LOADER_ID), consumer, loader, game
                ), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("consumer");
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactlyInAnyOrder(Constants.LOADER_ID, "core-game");
        assertThat(failures).allSatisfy(failure -> assertThat(failure.message())
                .contains("Duplicate plugin identifier"));
    }

    @Test
    @DisplayName("Invalid registered core metadata is not silently discarded during lenient recovery")
    void shouldNotDiscardAnInvalidCanonicalCore() {
        Metadata core = builder("core-x").dependencies(Map.of("missing", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThatThrownBy(() -> new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(core, metadata("independent")), failures::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Plugin [core-x] depends on missing component [missing]");
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("An equal core descriptor from a physical JAR is excluded without losing independent plugins")
    void shouldRecoverEqualCoreMetadataFromJar(@TempDir Path directory) throws IOException {
        Metadata core = metadata(Constants.LOADER_ID);
        Path archive = directory.resolve("core-copy.jar");
        AvrixTestFixtures.writeTextJar(archive, Map.of(
                Constants.METADATA_NAME, AvrixTestFixtures.manifest(Constants.LOADER_ID, "1.0.0")
        ));
        Metadata parsed = new PluginManifestParser().fromJarFile(archive, Constants.METADATA_NAME);
        Metadata consumer = builder("consumer").dependencies(Map.of(Constants.LOADER_ID, "1.0.0")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThat(parsed).isEqualTo(core).isNotSameAs(core);
        List<Metadata> result = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(parsed, metadata("independent"), consumer, core), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("consumer", "independent");
        assertDuplicateFailures(failures, Constants.LOADER_ID);
    }

    private static void assertDuplicateFailures(List<PluginLoadResult> failures, String id) {
        assertThat(failures).singleElement().satisfies(failure -> {
            assertThat(failure.pluginId()).isEqualTo(id);
            assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED);
            assertThat(failure.error()).isInstanceOf(IllegalStateException.class);
            assertThat(failure.message()).contains("Duplicate plugin identifier [" + id + "]");
        });
    }

    private static Metadata metadata(String id) {
        return AvrixTestFixtures.metadata(id, "1.0.0");
    }

    private static Metadata.Builder builder(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name(id)
                .version("1.0.0");
    }
}
