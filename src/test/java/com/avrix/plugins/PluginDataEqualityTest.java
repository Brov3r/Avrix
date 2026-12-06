package com.avrix.plugins;

import test.support.AvrixTestFixtures;
import com.avrix.core.Metadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification of {@link PluginData} equality semantics.
 */
@DisplayName("PluginData equality")
class PluginDataEqualityTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Descriptors with different paths and icons but equal ID and version are equal")
    void equalityIgnoresPathAndIcon() {
        Metadata metadata = AvrixTestFixtures.metadata("same-plugin", "1.0.0");
        PluginData first = new PluginData(
                tempDir.resolve("first/same-plugin.jar"),
                URI.create("file:/icons/first.png"),
                null,
                metadata
        );
        PluginData second = new PluginData(
                tempDir.resolve("second/same-plugin.jar"),
                URI.create("file:/icons/second.png"),
                null,
                metadata
        );

        assertThat(first.getPluginPath()).isNotEqualTo(second.getPluginPath());
        assertThat(first.getPluginIconURI()).isNotEqualTo(second.getPluginIconURI());
        assertThat(first).isEqualTo(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
    }

    @Test
    @DisplayName("Descriptors with different versions are not equal")
    void differentVersionsAreNotEqual() {
        Metadata firstMetadata = AvrixTestFixtures.metadata("same-plugin", "1.0.0");
        Metadata secondMetadata = AvrixTestFixtures.metadata("same-plugin", "2.0.0");
        PluginData first = new PluginData(tempDir.resolve("same-plugin.jar"), null, null, firstMetadata);
        PluginData second = new PluginData(tempDir.resolve("same-plugin.jar"), null, null, secondMetadata);

        assertThat(first).isNotEqualTo(second);
    }
}
