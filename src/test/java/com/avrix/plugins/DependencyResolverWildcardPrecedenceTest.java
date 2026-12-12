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
 * Verifies transitive precedence and deterministic best-effort wildcard ordering.
 */
class DependencyResolverWildcardPrecedenceTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Transitive hard dependencies take precedence over either wildcard direction")
    void shouldPreserveTransitiveHardDependencies(boolean before) {
        Metadata.Builder a = wildcard("a", before);
        Metadata.Builder b = builder("b");
        Metadata.Builder c = builder("c");
        if (before) {
            a.dependencies(Map.of("b", ">=1.0.0"));
            b.dependencies(Map.of("c", ">=1.0.0"));
        } else {
            b.dependencies(Map.of("a", ">=1.0.0"));
            c.dependencies(Map.of("b", ">=1.0.0"));
        }
        List<Metadata> candidates = List.of(a.build(), b.build(), c.build(), builder("z").build());
        List<String> expected = before ? List.of("c", "b", "a", "z") : List.of("z", "a", "b", "c");

        assertOrders(candidates, expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Transitive explicit ordering takes precedence over either wildcard direction")
    void shouldPreserveTransitiveExplicitOrdering(boolean before) {
        Metadata a = wildcard("a", before).build();
        Metadata.Builder b = builder("b");
        Metadata.Builder c = builder("c");
        if (before) {
            b.loadBefore("a");
            c.loadBefore("b");
        } else {
            b.loadAfter("a");
            c.loadAfter("b");
        }
        List<Metadata> candidates = List.of(a, b.build(), c.build(), builder("z").build());
        List<String> expected = before ? List.of("c", "b", "a", "z") : List.of("z", "a", "b", "c");

        assertOrders(candidates, expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Later wildcard batches account for paths introduced by earlier wildcard batches")
    void shouldPreserveReachabilityBetweenWildcardBatches(boolean before) {
        Metadata.Builder a = wildcard("a-wildcard", before);
        Metadata b = wildcard("b-wildcard", before).build();
        Metadata.Builder c = builder("c-chain");
        Metadata.Builder d = builder("d-chain");
        if (before) {
            a.dependencies(Map.of("c-chain", "*"));
            c.dependencies(Map.of("d-chain", "*"));
        } else {
            c.dependencies(Map.of("a-wildcard", "*"));
            d.dependencies(Map.of("c-chain", "*"));
        }
        List<Metadata> candidates = List.of(a.build(), b, c.build(), d.build(), builder("z-regular").build());
        List<String> expected = before
                ? List.of("d-chain", "c-chain", "a-wildcard", "b-wildcard", "z-regular")
                : List.of("z-regular", "b-wildcard", "a-wildcard", "c-chain", "d-chain");

        assertOrders(candidates, expected);
    }

    @Test
    @DisplayName("Hard dependencies remain authoritative when early and late wildcards disagree")
    void shouldKeepHardDependenciesBetweenOppositeWildcards() {
        Metadata early = wildcard("a-early", true).dependencies(Map.of("z-late", "*")).build();
        Metadata regular = builder("m-regular").build();
        Metadata late = wildcard("z-late", false).build();

        assertOrders(List.of(early, regular, late), List.of("z-late", "a-early", "m-regular"));
    }

    @Test
    @DisplayName("An earlier wildcard does not block a compatible wildcard edge between its ancestors")
    void shouldPreserveCompatibleOrderingBetweenSharedAncestors() {
        Metadata early = wildcard("a-early", true)
                .dependencies(Map.of("z-early", "*", "b-base", "*"))
                .build();
        Metadata base = builder("b-base").build();
        Metadata dependency = wildcard("z-early", true).build();

        assertOrders(List.of(early, base, dependency), List.of("z-early", "b-base", "a-early"));
    }

    @Test
    @DisplayName("Explicit cycles stay errors without excluding an unrelated wildcard plugin")
    void shouldNotHideExplicitCyclesOrExpandTheirMembership() {
        Metadata a = wildcard("a", true).dependencies(Map.of("b", "*")).build();
        Metadata b = builder("b").loadAfter("a").build();
        Metadata independent = wildcard("independent", true).build();
        List<Metadata> candidates = List.of(independent, b, a);

        assertThatThrownBy(() -> new DependencyResolver(List.of(), true).resolve(candidates))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cyclic plugin dependency or load order detected. Circular nodes: a, b");

        List<PluginLoadResult> failures = new ArrayList<>();
        List<Metadata> result = new DependencyResolver(List.of()).resolveAvailable(candidates, failures::add);

        assertThat(result).extracting(Metadata::id).containsExactly("independent");
        assertThat(failures).extracting(PluginLoadResult::pluginId).containsExactlyInAnyOrder("a", "b");
        assertThat(failures).allSatisfy(failure -> {
            assertThat(failure.status()).isEqualTo(PluginLoadStatus.FAILED);
            assertThat(failure.message()).contains("Circular nodes: a, b");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Independent wildcard groups retain the existing identifier tie-break in both directions")
    void shouldKeepDeterministicOrderForModerateWildcardGroups(boolean before) {
        List<Metadata> candidates = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String id = "plugin-%04d".formatted(i);
            candidates.add(wildcard(id, before).build());
            expected.add(id);
        }
        Collections.reverse(candidates);
        if (!before) {
            Collections.reverse(expected);
        }

        assertThat(new DependencyResolver(List.of()).resolve(candidates))
                .extracting(Metadata::id)
                .containsExactlyElementsOf(expected);
    }

    private static void assertOrders(List<Metadata> candidates, List<String> expected) {
        List<Metadata> reversed = new ArrayList<>(candidates);
        Collections.reverse(reversed);
        List<Metadata> rotated = new ArrayList<>(candidates);
        Collections.rotate(rotated, 1);
        for (List<Metadata> permutation : List.of(candidates, reversed, rotated)) {
            assertThat(new DependencyResolver(List.of(), true).resolve(permutation))
                    .extracting(Metadata::id)
                    .containsExactlyElementsOf(expected);
            List<PluginLoadResult> failures = new ArrayList<>();
            assertThat(new DependencyResolver(List.of()).resolveAvailable(permutation, failures::add))
                    .extracting(Metadata::id)
                    .containsExactlyElementsOf(expected);
            assertThat(failures).isEmpty();
        }
    }

    private static Metadata.Builder wildcard(String id, boolean before) {
        Metadata.Builder builder = builder(id);
        return before ? builder.loadBefore("*") : builder.loadAfter("*");
    }

    private static Metadata.Builder builder(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name(id)
                .version("1.0.0");
    }
}
