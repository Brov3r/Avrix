package com.avrix.plugins;

import test.support.AvrixTestFixtures;
import com.avrix.core.Metadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification of the reference-based core-plugin protection in {@link DependencyResolver#resolveAvailable}.
 */
@DisplayName("DependencyResolver core protection by identifier")
class DependencyResolverCoreIdentityTest {

    @Test
    @DisplayName("A copied core descriptor with the same ID stays protected like the original instance")
    void copiedCoreDescriptorRemainsProtectedByIdentifier() {
        Metadata core = coreMetadata();
        Metadata coreCopy = coreMetadata();
        Metadata bridge = new Metadata.Builder()
                .schema(AvrixTestFixtures.SCHEMA)
                .id("bridge")
                .name("Bridge")
                .version("1.0.0")
                .loadBefore("core-x")
                .build();
        Metadata dependent = new Metadata.Builder()
                .schema(AvrixTestFixtures.SCHEMA)
                .id("dependent")
                .name("Dependent")
                .version("1.0.0")
                .dependencies(Map.of("core-x", ">=1.0.0"))
                .build();

        List<PluginLoadResult> sameInstanceFailures = new ArrayList<>();
        List<Metadata> sameInstanceResult = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(core, bridge, dependent), sameInstanceFailures::add);

        List<PluginLoadResult> copiedFailures = new ArrayList<>();
        List<Metadata> copiedResult = new DependencyResolver(List.of(core))
                .resolveAvailable(List.of(coreCopy, bridge, dependent), copiedFailures::add);

        assertThat(sameInstanceResult).extracting(Metadata::id).containsExactly("dependent");
        assertThat(sameInstanceFailures).extracting(PluginLoadResult::pluginId)
                .contains("bridge")
                .doesNotContain("core-x");

        assertThat(copiedResult).as("core protection must not depend on object identity")
                .extracting(Metadata::id)
                .containsExactly("dependent");
        assertThat(copiedFailures).extracting(PluginLoadResult::pluginId)
                .contains("bridge")
                .doesNotContain("core-x");
    }

    private static Metadata coreMetadata() {
        return new Metadata.Builder()
                .schema(AvrixTestFixtures.SCHEMA)
                .id("core-x")
                .name("Core X")
                .version("1.0.0")
                .loadBefore("bridge")
                .build();
    }
}
