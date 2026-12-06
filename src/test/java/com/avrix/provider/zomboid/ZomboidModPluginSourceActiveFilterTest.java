package com.avrix.provider.zomboid;

import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that Workshop discovery only returns archives declared by active mods.
 */
class ZomboidModPluginSourceActiveFilterTest {

    /**
     * Discovers one active Workshop mod while an inactive sibling mod also declares a plugin archive.
     *
     * @param tempDir temporary directory containing the simulated Steam and Zomboid trees
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldReturnOnlyActiveWorkshopArchive(@TempDir Path tempDir) throws Exception {
        Path gameRoot = tempDir.resolve("steamapps").resolve("common").resolve("ProjectZomboid");
        Path cacheRoot = tempDir.resolve("Zomboid");
        Files.createDirectories(gameRoot);
        Files.createDirectories(cacheRoot.resolve("mods"));
        Files.writeString(cacheRoot.resolve("mods").resolve("default.txt"), """
                mods
                {
                    mod = active-mod,
                }
                """, StandardCharsets.UTF_8);

        Path activeJar = createWorkshopMod(tempDir, 1000000001L, "ActiveMod", "active-mod");
        createWorkshopMod(tempDir, 1000000002L, "InactiveMod", "inactive-mod");

        ZomboidModPluginSource source = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.0.0", false);

        List<PluginArchive> archives = source.scanArchives();

        assertThat(archives).hasSize(1);
        PluginArchive archive = archives.getFirst();
        assertThat(archive.file().toPath().toRealPath()).isEqualTo(activeJar.toRealPath());
        assertThat(archive.sourceType()).isEqualTo(PluginArchive.SOURCE_WORKSHOP);
        assertThat(archive.attributes()).containsEntry(PluginArchive.ATTRIBUTE_WORKSHOP_ID, "1000000001");
    }

    /**
     * Returns no archives when the active mod list is absent even if Workshop mods exist.
     *
     * @param tempDir temporary directory containing the simulated Steam tree
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldReturnNothingWithoutActiveModList(@TempDir Path tempDir) throws Exception {
        Path gameRoot = tempDir.resolve("steamapps").resolve("common").resolve("ProjectZomboid");
        Path cacheRoot = tempDir.resolve("Zomboid");
        Files.createDirectories(gameRoot);
        Files.createDirectories(cacheRoot.resolve("mods"));
        createWorkshopMod(tempDir, 1000000003L, "OrphanMod", "orphan-mod");

        ZomboidModPluginSource source = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.0.0", false);

        assertThat(source.scanArchives()).isEmpty();
    }

    private static Path createWorkshopMod(Path tempDir, long itemId, String folder, String modId) throws Exception {
        Path versionDir = tempDir.resolve("steamapps")
                .resolve("workshop")
                .resolve("content")
                .resolve("108600")
                .resolve(String.valueOf(itemId))
                .resolve("mods")
                .resolve(folder)
                .resolve("42");
        Files.createDirectories(versionDir);
        Files.writeString(versionDir.resolve("mod.info"), """
                id=%s
                name=%s
                author=Verification
                jarPlugins=plugin.jar
                """.formatted(modId, folder), StandardCharsets.UTF_8);
        Path jar = versionDir.resolve("plugin.jar");
        Files.write(jar, new byte[0]);
        return jar;
    }
}
