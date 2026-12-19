package com.avrix.provider.zomboid;

import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Covers configuration and manifest parsing through the public discovery contract. */
class ZomboidModConfigurationDiscoveryTest {
    @TempDir
    private Path directory;

    @ParameterizedTest
    @EnumSource(value = Environment.class, names = {"CLIENT", "SERVER"})
    void shouldPreserveSelectionMetadataAndDeclarationOrderWithBomAndQuoting(Environment environment)
            throws Exception {
        Path game = Files.createDirectories(directory.resolve("game"));
        Path cache = directory.resolve("cache");
        Path config = environment == Environment.SERVER
                ? cache.resolve("Server").resolve("profile.ini")
                : cache.resolve("mods").resolve("default.txt");
        Files.createDirectories(config.getParent());
        String activeMods = environment == Environment.SERVER
                ? "\uFEFFMods=CONFIGURED;unused\nMods=ignored\n"
                : "\uFEFFmods\n{\n    mod = CONFIGURED,\n}\nmaps\n{\n    mod = ignored,\n}\n";
        Files.writeString(config, activeMods, StandardCharsets.UTF_8);

        Path mod = cache.resolve("mods").resolve("FolderFallback");
        Path common = Files.createDirectories(mod.resolve("common"));
        Files.writeString(common.resolve("mod.info"), """
                id=common-id
                name=Common Name
                jarPlugins=common.jar
                """, StandardCharsets.UTF_8);
        Files.createFile(common.resolve("common.jar"));
        Path version = Files.createDirectories(mod.resolve("42"));
        Files.writeString(version.resolve("mod.info"), "\uFEFF" + """
                id="configured"
                name=
                name="Chosen Mod"
                name="Ignored Name"
                author=
                authors="Ada"
                author="Ignored Author"
                jarPlugins="first.jar; second.jar, first.jar"
                """, StandardCharsets.UTF_8);
        Path first = Files.createFile(version.resolve("first.jar"));
        Path second = Files.createFile(version.resolve("second.jar"));

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                game, cache, environment, "profile", "42.21.0", true).scanArchives();

        assertThat(archives).extracting(archive -> archive.file().toPath())
                .containsExactly(first.toRealPath(), second.toRealPath());
        assertThat(archives).allSatisfy(archive -> {
            assertThat(archive.sourceId()).isEqualTo("configured");
            assertThat(archive.sourceName()).isEqualTo("Chosen Mod");
            assertThat(archive.sourceType()).isEqualTo(PluginArchive.SOURCE_MOD);
            assertThat(archive.attributes()).containsEntry(PluginArchive.ATTRIBUTE_AUTHOR, "Ada");
        });
    }
}
