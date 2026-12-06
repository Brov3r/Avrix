package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies how the default {@link PluginManager#getUserPlugins()} filter treats deleted archives.
 */
@DisplayName("PluginManager user-plugin filtering")
class PluginManagerUserPluginsTest {

    @TempDir
    Path tempDirectory;

    /**
     * Shows that filtering excludes plugins whose archive no longer exists.
     *
     * @throws IOException if the temporary archive cannot be written or deleted
     */
    @Test
    @DisplayName("Should exclude a plugin whose archive was deleted after registration")
    void shouldExcludePluginWithDeletedArchive() throws IOException {
        Path archive = tempDirectory.resolve("deleted-plugin.jar");
        Files.writeString(archive, "not a real archive");

        Metadata deletedMetadata = metadata("deleted.plugin");
        PluginData deletedPlugin = new PluginData(archive, null, null, deletedMetadata);
        Files.delete(archive);

        assertThat(deletedPlugin.getPluginPath()).isPresent();
        assertThat(deletedPlugin.isSynthetic()).isTrue();

        Metadata syntheticMetadata = metadata("synthetic.core");
        PluginData syntheticCore = new PluginData(syntheticMetadata);
        Map<String, PluginData> plugins = Map.of(
                deletedMetadata.id(), deletedPlugin,
                syntheticMetadata.id(), syntheticCore
        );
        PluginManager manager = new PluginManager() {

            /** {@inheritDoc} */
            @Override
            public void init() {
            }

            /** {@inheritDoc} */
            @Override
            public void loadPlugins() {
            }

            /** {@inheritDoc} */
            @Override
            public void loadPlugin(PluginData container) {
            }

            /** {@inheritDoc} */
            @Override
            public Map<String, PluginData> getPlugins() {
                return plugins;
            }

            /** {@inheritDoc} */
            @Override
            public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
                return candidates;
            }
        };

        assertThat(manager.getUserPlugins()).isEmpty();
    }

    private static Metadata metadata(String id) {
        return new Metadata.Builder()
                .schema(Constants.METADATA_SCHEMA)
                .id(id)
                .name(id)
                .version("1.0.0")
                .environment(Environment.BOTH)
                .build();
    }
}
