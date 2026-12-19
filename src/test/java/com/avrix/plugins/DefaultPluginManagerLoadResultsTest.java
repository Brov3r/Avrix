package com.avrix.plugins;

import test.support.AvrixTestFixtures;
import test.support.ProbeClass;
import com.avrix.core.KnotClassLoader;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification of plugin-manager result bookkeeping across repeated discovery runs and duplicate identifiers.
 */
@DisplayName("DefaultPluginManager load-result verification")
class DefaultPluginManagerLoadResultsTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Second loadPlugins() keeps reporting already loaded plugins")
    void repeatedLoadPluginsKeepsLoadedResults() throws Exception {
        Path plugins = tempDir.resolve("plugins-repeated");
        Files.createDirectories(plugins);
        AvrixTestFixtures.writeTextJar(
                plugins.resolve("lib-one.jar"),
                Map.of(Constants.METADATA_NAME, AvrixTestFixtures.manifest("lib-one", "1.0.0"))
        );

        KnotClassLoader classLoader = new KnotClassLoader(new URL[0], ClassLoader.getSystemClassLoader());
        DefaultPluginManager manager = AvrixTestFixtures.manager(plugins, classLoader, tempDir);
        try {
            manager.init();
            manager.loadPlugins();
            List<PluginLoadResult> first = manager.getLoadResults();
            manager.loadPlugins();
            List<PluginLoadResult> second = manager.getLoadResults();

            assertThat(first)
                    .filteredOn(result -> result.pluginId().equals("lib-one"))
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.LOADED);
            assertThat(manager.getPlugins()).containsKey("lib-one");
            assertThat(second)
                    .filteredOn(result -> result.pluginId().equals("lib-one"))
                    .extracting(PluginLoadResult::status)
                    .containsExactly(PluginLoadStatus.LOADED);
        } finally {
            manager.close();
            classLoader.close();
        }
    }

    @Test
    @DisplayName("Two trusted archives with the same plugin ID load the first archive only")
    void duplicateTrustedPluginIdsLoadFirstArchive() throws Exception {
        Path plugins = tempDir.resolve("plugins-duplicate");
        Files.createDirectories(plugins);
        byte[] probeBytes = AvrixTestFixtures.classBytes(ProbeClass.class);
        Map<String, byte[]> firstJar = new LinkedHashMap<>();
        firstJar.put(Constants.METADATA_NAME,
                AvrixTestFixtures.manifest("dup-plugin", "1.0.0").getBytes(StandardCharsets.UTF_8));
        firstJar.put("dup/ProbeA.class", probeBytes);
        AvrixTestFixtures.writeJar(plugins.resolve("dup-a.jar"), firstJar);
        Map<String, byte[]> secondJar = new LinkedHashMap<>();
        secondJar.put(Constants.METADATA_NAME,
                AvrixTestFixtures.manifest("dup-plugin", "1.0.0").getBytes(StandardCharsets.UTF_8));
        secondJar.put("dup/ProbeB.class", probeBytes);
        AvrixTestFixtures.writeJar(plugins.resolve("dup-b.jar"), secondJar);

        KnotClassLoader classLoader = new KnotClassLoader(new URL[0], ClassLoader.getSystemClassLoader());
        DefaultPluginManager manager = AvrixTestFixtures.manager(plugins, classLoader, tempDir);
        try {
            manager.init();
            manager.loadPlugins();

            assertThat(manager.getLoadResults())
                    .filteredOn(result -> result.pluginId().equals("dup-plugin"))
                    .extracting(PluginLoadResult::status)
                    .containsExactlyInAnyOrder(PluginLoadStatus.LOADED, PluginLoadStatus.SKIPPED);
            assertThat(manager.getPlugins()).containsKey("dup-plugin");
            PluginData loaded = manager.getPlugins().get("dup-plugin");
            assertThat(loaded.getPluginPath()).isPresent();
            assertThat(loaded.getPluginPath().orElseThrow().getFileName().toString()).isEqualTo("dup-a.jar");
            assertThat(classLoader.findResource("dup/ProbeA.class")).isNotNull();
            assertThat(classLoader.findResource("dup/ProbeB.class")).isNull();
        } finally {
            manager.close();
            classLoader.close();
        }
    }
}
