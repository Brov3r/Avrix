package com.avrix.provider.zomboid;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies server Workshop duplicate resolution, fallback behavior, and strict diagnostics.
 */
@Isolated("One test temporarily attaches a log appender to the plugin source logger")
class ZomboidModPluginSourceWorkshopDuplicateTest {

    private Path tempDir;

    @BeforeEach
    void setUp(@TempDir Path directory) throws IOException {
        // Windows may supply an 8.3 alias for the temporary root, while discovery returns real paths.
        tempDir = directory.toRealPath();
    }

    /**
     * Verifies a server profile WorkshopItems match filters a broken duplicate before jar validation.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldPreferMatchingWorkshopItemAndSkipBrokenDuplicateInStrictMode() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        writeServerProfile(cacheRoot, """
                Mods=same
                WorkshopItems=2222222222
                """);
        writeWorkshopMod("1111111111", "OldCopy", "same", "legacy.jar");
        Path selectedVersion = writeWorkshopMod("2222222222", "NewCopy", "same", "current.jar", "current.jar");

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", true).scanArchives();

        assertThat(archives).hasSize(1);
        PluginArchive archive = archives.getFirst();
        assertThat(archive.file().toPath().toRealPath())
                .isEqualTo(selectedVersion.resolve("current.jar").toRealPath());
        assertThat(archive.attributes())
                .containsEntry(PluginArchive.ATTRIBUTE_WORKSHOP_ID, "2222222222");
    }

    /**
     * Verifies a profile mismatch keeps the Mods-based selection and logs the ambiguity in lenient mode.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldKeepFallbackAndWarnWhenWorkshopItemsDoNotMatch() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        writeServerProfile(cacheRoot, """
                WorkshopItems=3333333333
                Mods=same
                """);
        writeWorkshopMod("1111111111", "OldCopy", "same", "old.jar", "old.jar");
        writeWorkshopMod("2222222222", "NewCopy", "same", "new.jar", "new.jar");

        Logger logger = (Logger) LoggerFactory.getLogger(ZomboidModPluginSource.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        try {
            logger.setLevel(Level.WARN);
            logger.addAppender(events);

            List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                    gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", false).scanArchives();

            assertThat(archives)
                    .extracting(archive -> archive.attributes().get(PluginArchive.ATTRIBUTE_WORKSHOP_ID))
                    .containsExactlyInAnyOrder("1111111111", "2222222222");
            assertThat(events.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getFormattedMessage())
                                .contains("Duplicate active copies of mod [same]")
                                .contains("1111111111")
                                .contains("2222222222");
                    });
        } finally {
            logger.detachAppender(events);
            logger.setLevel(previousLevel);
            events.stop();
        }
    }

    /**
     * Verifies strict mode reports remaining duplicate mod copies when the profile does not resolve them.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldAbortInStrictModeOnRemainingDuplicateModCopies() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        writeServerProfile(cacheRoot, """
                Mods=same
                """);
        writeWorkshopMod("1111111111", "OldCopy", "same", "old.jar", "old.jar");
        writeWorkshopMod("2222222222", "NewCopy", "same", "new.jar", "new.jar");

        assertThatThrownBy(() -> ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", true).scanArchives())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate active copies of mod [same]")
                .hasMessageContaining("1111111111")
                .hasMessageContaining("2222222222");
    }

    /**
     * Verifies client discovery keeps all active Workshop copies without server-side filtering.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldNotFilterClientWorkshopCopies() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        Path modsDirectory = Files.createDirectories(cacheRoot.resolve("mods"));
        Files.writeString(modsDirectory.resolve("default.txt"), """
                mods
                {
                    mod = same,
                }
                """, StandardCharsets.UTF_8);
        writeWorkshopMod("1111111111", "OldCopy", "same", "old.jar", "old.jar");
        writeWorkshopMod("2222222222", "NewCopy", "same", "new.jar", "new.jar");

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.21.0", false).scanArchives();

        assertThat(archives)
                .extracting(archive -> archive.attributes().get(PluginArchive.ATTRIBUTE_WORKSHOP_ID))
                .containsExactlyInAnyOrder("1111111111", "2222222222");
    }

    /**
     * Verifies a selected Workshop copy does not filter a local mod declaring the same identifier.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldNotFilterLocalModWhenWorkshopCopyIsSelected() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        writeServerProfile(cacheRoot, """
                Mods=same
                WorkshopItems=2222222222
                """);
        Path localVersion = writeLocalMod(cacheRoot, "LocalCopy", "same", "local.jar", "local.jar");
        writeWorkshopMod("1111111111", "OldCopy", "same", "old.jar", "old.jar");
        Path selectedVersion = writeWorkshopMod("2222222222", "NewCopy", "same", "new.jar", "new.jar");

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", false).scanArchives();

        assertThat(archives)
                .extracting(archive -> archive.file().toPath().toAbsolutePath().normalize())
                .containsExactly(
                        selectedVersion.resolve("new.jar").toAbsolutePath().normalize(),
                        localVersion.resolve("local.jar").toAbsolutePath().normalize()
                );
    }

    /**
     * Verifies an empty folder without mod.info does not hide a valid copy or trigger a duplicate error.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldIgnoreWorkshopFolderWithoutModInfoWhenGroupingCopies() throws Exception {
        Path gameRoot = Files.createDirectories(tempDir.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = tempDir.resolve("Zomboid");
        writeServerProfile(cacheRoot, """
                Mods=same
                WorkshopItems=2222222222
                """);
        Path workingVersion = writeWorkshopMod("1111111111", "WorkingCopy", "same", "current.jar", "current.jar");
        Files.createDirectories(tempDir.resolve("steamapps")
                .resolve("workshop")
                .resolve("content")
                .resolve("108600")
                .resolve("2222222222")
                .resolve("mods")
                .resolve("same"));

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", true).scanArchives();

        assertThat(archives).hasSize(1);
        PluginArchive archive = archives.getFirst();
        assertThat(archive.file().toPath().toRealPath())
                .isEqualTo(workingVersion.resolve("current.jar").toRealPath());
        assertThat(archive.attributes())
                .containsEntry(PluginArchive.ATTRIBUTE_WORKSHOP_ID, "1111111111");
    }

    private void writeServerProfile(Path cacheRoot, String content) throws IOException {
        Path serverDirectory = Files.createDirectories(cacheRoot.resolve("Server"));
        Files.writeString(serverDirectory.resolve("profile.ini"), content, StandardCharsets.UTF_8);
    }

    private Path writeWorkshopMod(
            String itemId,
            String folder,
            String modId,
            String jarPlugins,
            String... jars
    ) throws IOException {
        Path version = tempDir.resolve("steamapps")
                .resolve("workshop")
                .resolve("content")
                .resolve("108600")
                .resolve(itemId)
                .resolve("mods")
                .resolve(folder)
                .resolve("42");
        writeModVersion(version, modId, jarPlugins, jars);
        return version;
    }

    private Path writeLocalMod(Path cacheRoot, String folder, String modId, String jarPlugins, String... jars)
            throws IOException {
        Path version = cacheRoot.resolve("mods").resolve(folder).resolve("42");
        writeModVersion(version, modId, jarPlugins, jars);
        return version;
    }

    private static void writeModVersion(Path version, String modId, String jarPlugins, String... jars)
            throws IOException {
        Files.createDirectories(version);
        Files.writeString(version.resolve("mod.info"), """
                id=%s
                name=%s
                author=Verification
                jarPlugins=%s
                """.formatted(modId, modId, jarPlugins), StandardCharsets.UTF_8);
        for (String jar : jars) {
            Files.createFile(version.resolve(jar));
        }
    }
}
