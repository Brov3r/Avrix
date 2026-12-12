package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies immediate causes, revalidation, and failure precedence during missing-dependency propagation.
 */
class DependencyResolverCascadeDiagnosticsTest {

    @Test
    @DisplayName("Reverse-ID cascades report each immediate missing dependency and retain soft successors")
    void shouldReportImmediateCausesInDeterministicOrder() {
        Metadata root = builder("z-root").dependencies(Map.of("absent", "*")).build();
        Metadata middle = builder("m-middle").dependencies(Map.of("z-root", "*")).build();
        Metadata leaf = builder("a-leaf").dependencies(Map.of("m-middle", "*")).build();
        Metadata soft = builder("soft").loadAfter("a-leaf").loadBefore("z-root").build();
        Metadata independent = builder("independent").build();
        List<Metadata> candidates = List.of(leaf, root, soft, independent, middle);
        List<Metadata> reversed = new ArrayList<>(candidates);
        Collections.reverse(reversed);

        for (List<Metadata> permutation : List.of(candidates, reversed)) {
            List<PluginLoadResult> failures = new ArrayList<>();
            List<Metadata> result = new DependencyResolver(List.of()).resolveAvailable(permutation, failures::add);

            assertThat(result).extracting(Metadata::id).containsExactly("independent", "soft");
            assertThat(failures).extracting(PluginLoadResult::pluginId)
                    .containsExactly("z-root", "m-middle", "a-leaf");
            assertMissingCause(failures.get(0), "z-root", "absent");
            assertMissingCause(failures.get(1), "m-middle", "z-root");
            assertMissingCause(failures.get(2), "a-leaf", "m-middle");
            assertThat(failures.get(1).error()).isNotSameAs(failures.get(0).error());
            assertThat(failures.get(2).error()).isNotSameAs(failures.get(1).error());
        }
    }

    @Test
    @DisplayName("A previously valid join is rechecked once its prerequisite is excluded and is not reported twice")
    void shouldRevalidateJoinsWithoutDuplicateFailures() {
        Metadata root = builder("z-root").dependencies(Map.of("absent", "*")).build();
        Metadata left = builder("m-left").dependencies(Map.of("z-root", "*")).build();
        Metadata right = builder("n-right").dependencies(Map.of("z-root", "*")).build();
        Metadata join = builder("a-join").dependencies(Map.of("m-left", "*", "n-right", "*")).build();
        Metadata leaf = builder("b-leaf").dependencies(Map.of("a-join", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of())
                .resolveAvailable(List.of(root, leaf, right, join, left), failures::add);

        assertThat(result).isEmpty();
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactly("z-root", "m-left", "a-join", "b-leaf", "n-right");
        assertMissingCause(failures.get(2), "a-join", "m-left");
        assertMissingCause(failures.get(3), "b-leaf", "a-join");
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "wildcards", "self-after", "self-before"})
    @DisplayName("Other validation failures keep their original diagnostics and precedence within a cascade")
    void shouldDeferOtherValidationToNormalResolution(String kind) {
        Metadata root = builder("a-root").dependencies(Map.of("absent", "*")).build();
        Metadata.Builder blocker = builder("b-blocker");
        String expectedMessage = switch (kind) {
            case "version" -> {
                blocker.dependencies(Map.of("library", ">=2.0.0"));
                yield "Plugin [b-blocker] requires [library] matching [>=2.0.0], but found version [1.0.0]";
            }
            case "wildcards" -> {
                blocker.dependencies(Map.of("a-root", "*")).loadBefore("*").loadAfter("*");
                yield "Plugin [b-blocker] cannot declare both loadBefore and loadAfter wildcards";
            }
            case "self-after" -> {
                blocker.loadAfter("b-blocker");
                yield "Plugin [b-blocker] cannot declare loadAfter itself";
            }
            case "self-before" -> {
                blocker.loadBefore("b-blocker");
                yield "Plugin [b-blocker] cannot declare loadBefore itself";
            }
            default -> throw new IllegalArgumentException("Unknown validation case: " + kind);
        };
        Metadata child = builder("c-child").dependencies(Map.of("a-root", "*")).build();
        Metadata leaf = builder("d-leaf").dependencies(Map.of("c-child", "*")).build();
        Metadata library = builder("library").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of())
                .resolveAvailable(List.of(leaf, library, child, blocker.build(), root), failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("library");
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactly("a-root", "b-blocker", "c-child", "d-leaf");
        assertThat(failures.get(1).error()).hasMessage(expectedMessage);
        assertMissingCause(failures.get(2), "c-child", "a-root");
        assertMissingCause(failures.get(3), "d-leaf", "c-child");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("A cascade stops at a protected registered core or its equal copy before reporting later failures")
    void shouldStopAtProtectedCoreWithoutDiscardingIt(boolean useCopy) {
        Metadata root = builder("a-root").dependencies(Map.of("absent", "*")).build();
        Metadata core = builder("b-core").dependencies(Map.of("a-root", "*")).build();
        Metadata supplied = useCopy ? builder("b-core").dependencies(Map.of("a-root", "*")).build() : core;
        Metadata sibling = builder("c-sibling").dependencies(Map.of("a-root", "*")).build();
        Metadata consumer = builder("d-consumer").dependencies(Map.of("b-core", "*")).build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThat(supplied).isEqualTo(core);
        assertThatThrownBy(() -> new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(consumer, sibling, supplied, root), failures::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Plugin [b-core] depends on missing component [a-root]");
        assertThat(failures).extracting(PluginLoadResult::pluginId).containsExactly("a-root");
        assertMissingCause(failures.getFirst(), "a-root", "absent");
    }

    private static void assertMissingCause(PluginLoadResult failure, String id, String requiredId) {
        assertThat(failure.pluginId()).isEqualTo(id);
        assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED);
        assertThat(failure.error()).isInstanceOf(IllegalStateException.class)
                .hasMessage("Plugin [%s] depends on missing component [%s]".formatted(id, requiredId));
    }

    private static Metadata.Builder builder(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name(id)
                .version("1.0.0");
    }
}
