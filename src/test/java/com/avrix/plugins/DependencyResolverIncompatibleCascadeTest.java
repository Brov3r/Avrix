package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that version-incompatible hard dependencies are excluded in the same cascade as missing dependencies.
 */
class DependencyResolverIncompatibleCascadeTest {

    @Test
    @DisplayName("Mixed missing and incompatible dependencies report immediate causes in identifier order")
    void shouldReportMixedDependencyCausesInIdentifierOrder() {
        Metadata library = builder("library").build();
        Metadata validLow = builder("alpha-valid").dependencies(Map.of("library", ">=1.0.0")).build();
        Metadata incompatibleCaret = builder("beta-incompatible")
                .dependencies(Map.of("library", "^2.0.0"))
                .build();
        Metadata missingDelta = builder("delta-missing").dependencies(Map.of("absent", "*")).build();
        Metadata incompatibleMajor = builder("epsilon-incompatible")
                .dependencies(Map.of("library", ">999.0.0"))
                .build();
        Metadata missingGamma = builder("gamma-missing").dependencies(Map.of("absent", "*")).build();
        Metadata validZeta = builder("zeta-valid").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of()).resolveAvailable(
                List.of(validZeta, incompatibleMajor, missingGamma, validLow, library,
                        incompatibleCaret, missingDelta),
                failures::add
        );

        assertThat(result).extracting(Metadata::id)
                .containsExactly("library", "alpha-valid", "zeta-valid");
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactly(
                        "beta-incompatible",
                        "delta-missing",
                        "epsilon-incompatible",
                        "gamma-missing"
                );
        assertFailure(failures.get(0), "beta-incompatible",
                "Plugin [beta-incompatible] requires [library] matching [^2.0.0], but found version [1.0.0]");
        assertMissingCause(failures.get(1), "delta-missing", "absent");
        assertFailure(failures.get(2), "epsilon-incompatible",
                "Plugin [epsilon-incompatible] requires [library] matching [>999.0.0], "
                        + "but found version [1.0.0]");
        assertMissingCause(failures.get(3), "gamma-missing", "absent");
        for (int index = 1; index < failures.size(); index++) {
            assertThat(failures.get(index).error()).isNotSameAs(failures.get(index - 1).error());
        }
    }

    @Test
    @DisplayName("An incompatible root cascades through transitive and shared dependents with immediate causes")
    void shouldCascadeIncompatibleRootWithImmediateCauses() {
        Metadata root = builder("z-root").dependencies(Map.of("library", ">=2.0.0")).build();
        Metadata left = builder("m-left").dependencies(Map.of("z-root", "*")).build();
        Metadata right = builder("n-right").dependencies(Map.of("z-root", "*")).build();
        Metadata join = builder("a-join").dependencies(Map.of("m-left", "*", "n-right", "*")).build();
        Metadata leaf = builder("b-leaf").dependencies(Map.of("a-join", "*")).build();
        Metadata soft = builder("soft").loadAfter("a-join").loadBefore("z-root").build();
        Metadata independent = builder("independent").build();
        Metadata library = builder("library").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        List<Metadata> result = new DependencyResolver(List.of()).resolveAvailable(
                List.of(leaf, root, soft, independent, library, join, left, right),
                failures::add
        );

        assertThat(result).extracting(Metadata::id).containsExactly("independent", "library", "soft");
        assertThat(failures).extracting(PluginLoadResult::pluginId)
                .containsExactly("z-root", "m-left", "a-join", "b-leaf", "n-right");
        assertFailure(failures.get(0), "z-root",
                "Plugin [z-root] requires [library] matching [>=2.0.0], but found version [1.0.0]");
        assertMissingCause(failures.get(1), "m-left", "z-root");
        assertMissingCause(failures.get(2), "a-join", "m-left");
        assertMissingCause(failures.get(3), "b-leaf", "a-join");
        assertMissingCause(failures.get(4), "n-right", "z-root");
        for (int index = 1; index < failures.size(); index++) {
            assertThat(failures.get(index).error()).isNotSameAs(failures.get(index - 1).error());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("An incompatible dependency cascade stops before a protected core descriptor")
    void shouldStopAtProtectedCoreAfterIncompatibleFailure(boolean useCopy) {
        Metadata root = builder("a-root").dependencies(Map.of("library", ">=2.0.0")).build();
        Metadata core = builder("b-core").dependencies(Map.of("a-root", "*")).build();
        Metadata supplied = useCopy ? builder("b-core").dependencies(Map.of("a-root", "*")).build() : core;
        Metadata sibling = builder("c-sibling").dependencies(Map.of("a-root", "*")).build();
        Metadata consumer = builder("d-consumer").dependencies(Map.of("b-core", "*")).build();
        Metadata library = builder("library").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThat(supplied).isEqualTo(core);
        assertThatThrownBy(() -> new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(consumer, sibling, supplied, root, library), failures::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Plugin [b-core] depends on missing component [a-root]");
        assertThat(failures).extracting(PluginLoadResult::pluginId).containsExactly("a-root");
        assertFailure(failures.getFirst(), "a-root",
                "Plugin [a-root] requires [library] matching [>=2.0.0], but found version [1.0.0]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"wildcards", "self-after"})
    @DisplayName("Other validation keeps its precedence during an incompatible dependency cascade")
    void shouldPreserveOtherValidationPrecedenceDuringIncompatibleCascade(String kind) {
        Metadata root = builder("a-root").dependencies(Map.of("library", ">=2.0.0")).build();
        Metadata.Builder blocker = builder("b-blocker");
        String expectedMessage = switch (kind) {
            case "wildcards" -> {
                blocker.loadBefore("*").loadAfter("*");
                yield "Plugin [b-blocker] cannot declare both loadBefore and loadAfter wildcards";
            }
            case "self-after" -> {
                blocker.loadAfter("b-blocker");
                yield "Plugin [b-blocker] cannot declare loadAfter itself";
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
        assertFailure(failures.get(0), "a-root",
                "Plugin [a-root] requires [library] matching [>=2.0.0], but found version [1.0.0]");
        assertFailure(failures.get(1), "b-blocker", expectedMessage);
        assertMissingCause(failures.get(2), "c-child", "a-root");
        assertMissingCause(failures.get(3), "d-leaf", "c-child");
    }

    @Test
    @DisplayName("Strict conflicts keep priority over incompatible dependency exclusion during available resolution")
    void shouldKeepStrictConflictPriority() {
        Metadata library = builder("library").build();
        Metadata incompatible = builder("alpha-incompatible")
                .dependencies(Map.of("library", ">=2.0.0"))
                .build();
        Metadata conflicting = builder("beta-conflicting").conflicts("gamma-target").build();
        Metadata target = builder("gamma-target").build();
        List<PluginLoadResult> failures = new ArrayList<>();

        assertThatThrownBy(() -> new DependencyResolver(List.of(), true)
                .resolveAvailable(List.of(incompatible, conflicting, target, library), failures::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Plugin [beta-conflicting] conflicts with installed plugin [gamma-target]");
        assertThat(failures).isEmpty();
    }

    private static void assertFailure(PluginLoadResult failure, String id, String expectedMessage) {
        assertThat(failure.pluginId()).isEqualTo(id);
        assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED);
        assertThat(failure.error()).isInstanceOf(IllegalStateException.class)
                .hasMessage(expectedMessage);
    }

    private static void assertMissingCause(PluginLoadResult failure, String id, String requiredId) {
        assertFailure(failure, id, "Plugin [%s] depends on missing component [%s]".formatted(id, requiredId));
    }

    private static Metadata.Builder builder(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name(id)
                .version("1.0.0");
    }
}
