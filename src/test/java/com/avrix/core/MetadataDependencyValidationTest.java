package com.avrix.core;

import com.avrix.utils.Constants;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies rejection of normalized duplicate dependency identifiers in Java metadata construction.
 */
class MetadataDependencyValidationTest {

    @ParameterizedTest
    @ValueSource(ints = {Constants.METADATA_SCHEMA, Constants.METADATA_SCHEMA_2})
    void shouldRejectNormalizedDuplicateDependenciesInConstructor(int schema) {
        Map<String, String> dependencies = new LinkedHashMap<>();
        dependencies.put("library", "*");
        dependencies.put(" library ", ">=1.0.0");

        assertThatThrownBy(() -> new Metadata(
                schema,
                "Duplicate Dependencies",
                "Duplicate normalized identifiers",
                "duplicate-deps",
                "1.0.0",
                Environment.BOTH,
                List.of(),
                "UNLICENSED",
                List.of(),
                dependencies,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Duplicate dependency identifier [library]");
    }

    @ParameterizedTest
    @ValueSource(ints = {Constants.METADATA_SCHEMA, Constants.METADATA_SCHEMA_2})
    void shouldRejectNormalizedDuplicateDependenciesFromBuilder(int schema) {
        Metadata.Builder builder = new Metadata.Builder()
                .schema(schema)
                .id("duplicate-deps")
                .name("Duplicate Dependencies")
                .version("1.0.0")
                .addDependency("library", "*")
                .addDependency(" library ", ">=1.0.0");

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Duplicate dependency identifier [library]");
    }
}
