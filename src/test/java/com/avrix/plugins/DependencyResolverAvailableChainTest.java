package com.avrix.plugins;

import com.avrix.core.Metadata;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the deterministic removal behavior that makes {@code resolveAvailable} retry resolution.
 */
class DependencyResolverAvailableChainTest {
    private static final int CHAIN_SIZE = 6;

    /**
     * Resolves a chain whose every dependency constraint is unsatisfiable and verifies the surviving prefix.
     */
    @Test
    void shouldDropUnavailablePluginsAndKeepValidPrefix() {
        List<Metadata> candidates = chain(">999.0.0");
        AtomicInteger failures = new AtomicInteger();

        List<Metadata> remaining = new DependencyResolver(List.of())
                .resolveAvailable(candidates, result -> failures.incrementAndGet());

        assertThat(failures).hasValue(CHAIN_SIZE - 1);
        assertThat(remaining).extracting(Metadata::id).containsExactly("plugin-0000");
    }

    /**
     * Resolves a valid chain and verifies the dependency order is still produced.
     */
    @Test
    void shouldResolveValidChainInDependencyOrder() {
        List<Metadata> candidates = chain(">=1.0.0");
        AtomicInteger failures = new AtomicInteger();

        List<Metadata> resolved = new DependencyResolver(List.of())
                .resolveAvailable(candidates, result -> failures.incrementAndGet());

        assertThat(failures).hasValue(0);
        assertThat(resolved).extracting(Metadata::id)
                .containsExactly(
                        "plugin-0000",
                        "plugin-0001",
                        "plugin-0002",
                        "plugin-0003",
                        "plugin-0004",
                        "plugin-0005"
                );
    }

    private static List<Metadata> chain(String constraint) {
        List<Metadata> candidates = new ArrayList<>(CHAIN_SIZE);
        for (int index = 0; index < CHAIN_SIZE; index++) {
            Metadata.Builder builder = new Metadata.Builder()
                    .schema(1)
                    .id("plugin-" + String.format("%04d", index))
                    .name("Plugin " + index)
                    .version("1.0.0");
            if (index > 0) {
                builder.dependencies(Map.of("plugin-" + String.format("%04d", index - 1), constraint));
            }
            candidates.add(builder.build());
        }
        return candidates;
    }
}
