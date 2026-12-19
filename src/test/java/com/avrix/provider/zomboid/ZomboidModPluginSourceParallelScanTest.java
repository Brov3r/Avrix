package com.avrix.provider.zomboid;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for bounded parallel probing of mod directories and jarPlugins diagnostics.
 */
@Isolated("One test temporarily changes the plugin source logger")
class ZomboidModPluginSourceParallelScanTest {

    @TempDir
    private Path directory;

    /**
     * Verifies that probing many mod directories preserves declaration and traversal order.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldPreserveArchiveOrderAcrossManyLocalMods() throws Exception {
        Path gameRoot = Files.createDirectories(directory.resolve("game"));
        Path cacheRoot = directory.resolve("Zomboid");
        Path modsRoot = Files.createDirectories(cacheRoot.resolve("mods"));

        List<String> modIds = new ArrayList<>();
        int modCount = 40;
        for (int index = 0; index < modCount; index++) {
            String modId = "mod-" + String.format("%03d", index);
            modIds.add(modId);
            writeMod(modsRoot, "Mod" + String.format("%03d", index), "42", modId,
                    "a.jar;b.jar", "a.jar", "b.jar");
        }
        Files.writeString(
                modsRoot.resolve("default.txt"),
                clientModList(modIds),
                StandardCharsets.UTF_8
        );

        List<Path> expected = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(modsRoot)) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    expected.add(entry.resolve("42").resolve("a.jar").toRealPath());
                    expected.add(entry.resolve("42").resolve("b.jar").toRealPath());
                }
            }
        }

        ZomboidModPluginSource source = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.21.0", true);
        List<PluginArchive> archives = source.scanArchives();

        assertThat(archives).hasSize(modCount * 2);
        assertThat(archives)
                .extracting(archive -> archive.file().toPath())
                .containsExactlyElementsOf(expected);
    }

    /**
     * Verifies active-only Workshop selection across many items with three mod layers and no
     * filtering by WorkshopItems.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldDiscoverOnlyActiveModInLargeWorkshopSet() throws Exception {
        Path gameRoot = Files.createDirectories(directory.resolve("steamapps/common/ProjectZomboid"));
        Path cacheRoot = directory.resolve("Zomboid");
        Path serverConfig = cacheRoot.resolve("Server").resolve("profile.ini");
        Files.createDirectories(serverConfig.getParent());
        Files.writeString(serverConfig, """
                PublicName=Test
                Mods=active-mod
                WorkshopItems=999999999
                """, StandardCharsets.UTF_8);

        Path workshopRoot = Files.createDirectories(
                directory.resolve("steamapps/workshop/content/108600"));
        int inactiveCount = 64;
        for (int index = 0; index < inactiveCount; index++) {
            long itemId = 1000000000L + index;
            Path itemMods = createItemModsRoot(workshopRoot, itemId);
            String modId = "inactive-" + index;
            Path modRoot = Files.createDirectories(itemMods.resolve("InactiveMod"));
            writeModLayer(modRoot.resolve("common"), modId, modId, "inactive.jar", "inactive.jar");
            writeModLayer(modRoot.resolve("42.20"), modId, modId, "inactive.jar", "inactive.jar");
            writeModLayer(modRoot.resolve("42.21"), modId, modId, "inactive.jar", "inactive.jar");
        }

        long activeItemId = 1000000007L;
        Path activeMods = createItemModsRoot(workshopRoot, activeItemId);
        Path activeRoot = Files.createDirectories(activeMods.resolve("ActiveMod"));
        Path common = Files.createDirectories(activeRoot.resolve("common"));
        Files.writeString(common.resolve("mod.info"), """
                id=active-mod
                name=Active Mod
                author=Verification
                jarPlugins=fallback.jar
                """, StandardCharsets.UTF_8);
        Path selected = Files.createDirectories(activeRoot.resolve("42.21"));
        Files.writeString(selected.resolve("mod.info"), """
                id=active-mod
                name=Active Mod
                """, StandardCharsets.UTF_8);
        Path activeJar = Files.createFile(selected.resolve("fallback.jar"));

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.SERVER, "profile", "42.21.0", true).scanArchives();

        assertThat(archives).hasSize(1);
        PluginArchive archive = archives.getFirst();
        assertThat(archive.file().toPath().toRealPath()).isEqualTo(activeJar.toRealPath());
        assertThat(archive.sourceId()).isEqualTo("active-mod");
        assertThat(archive.sourceType()).isEqualTo(PluginArchive.SOURCE_WORKSHOP);
        assertThat(archive.attributes())
                .containsEntry(PluginArchive.ATTRIBUTE_WORKSHOP_ID, String.valueOf(activeItemId));
    }

    /**
     * Verifies strict discovery errors still abort after parallel probing while lenient mode keeps
     * valid archives.
     *
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldKeepStrictFailureAndLenientResultAcrossManyMods() throws Exception {
        Path gameRoot = Files.createDirectories(directory.resolve("game"));
        Path cacheRoot = directory.resolve("Zomboid");
        Path modsRoot = Files.createDirectories(cacheRoot.resolve("mods"));

        for (int index = 0; index < 38; index++) {
            writeMod(modsRoot, "Inactive" + String.format("%03d", index), "42",
                    "inactive-" + index, "plugin.jar", "plugin.jar");
        }
        writeMod(modsRoot, "ValidMod", "42", "valid-mod", "valid.jar", "valid.jar");
        writeMod(modsRoot, "MissingMod", "42", "missing-mod", "missing.jar");
        Files.writeString(
                modsRoot.resolve("default.txt"),
                clientModList(List.of("valid-mod", "missing-mod")),
                StandardCharsets.UTF_8
        );

        assertThatThrownBy(() -> ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.21.0", true).scanArchives())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing.jar")
                .hasMessageContaining("mod [missing-mod]");

        List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                gameRoot, cacheRoot, Environment.CLIENT, null, "42.21.0", false).scanArchives();

        assertThat(archives)
                .extracting(archive -> archive.file().getName())
                .containsExactly("valid.jar");
    }

    /**
     * Verifies lenient mode logs a useful warning with the reason for rejected jarPlugins paths.
     *
     * @param declaredPath    jarPlugins value written to mod.info
     * @param expectedReason  diagnostic fragment expected in the warning
     * @throws Exception if fixture setup fails
     */
    @ParameterizedTest
    @MethodSource("rejectedJarPluginPaths")
    void shouldLogRejectedJarPluginPathReasonInLenientMode(
            String declaredPath,
            String expectedReason
    ) throws Exception {
        Path gameRoot = Files.createDirectories(directory.resolve("game"));
        Path cacheRoot = directory.resolve("Zomboid");
        Path modsRoot = Files.createDirectories(cacheRoot.resolve("mods"));
        Files.writeString(
                modsRoot.resolve("default.txt"),
                clientModList(List.of("active-mod")),
                StandardCharsets.UTF_8
        );
        Path version = Files.createDirectories(modsRoot.resolve("ActiveMod").resolve("42"));
        Files.writeString(version.resolve("mod.info"), """
                id=active-mod
                jarPlugins=%s
                """.formatted(declaredPath), StandardCharsets.UTF_8);

        Logger logger = (Logger) LoggerFactory.getLogger(ZomboidModPluginSource.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        try {
            logger.setLevel(Level.WARN);
            logger.addAppender(events);

            List<PluginArchive> archives = ZomboidModPluginSource.forCacheRoot(
                    gameRoot, cacheRoot, Environment.CLIENT, null, "42.21.0", false).scanArchives();

            assertThat(archives).isEmpty();
            assertThat(events.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getFormattedMessage())
                                .contains(expectedReason)
                                .contains("in mod [active-mod]");
                    });
        } finally {
            logger.detachAppender(events);
            logger.setLevel(previousLevel);
            events.stop();
        }
    }

    private static Stream<Arguments> rejectedJarPluginPaths() {
        return Stream.of(
                Arguments.of("bad\u0000path.jar", "Invalid jarPlugins path"),
                Arguments.of("..\\outside.jar", "must not contain '..'"),
                Arguments.of("C:\\outside.jar", "Absolute or rooted")
        );
    }

    private static Path createItemModsRoot(Path workshopRoot, long itemId) throws IOException {
        return Files.createDirectories(workshopRoot.resolve(String.valueOf(itemId)).resolve("mods"));
    }

    private static void writeModLayer(
            Path layer,
            String id,
            String name,
            String jarPlugins,
            String... jars
    ) throws IOException {
        Files.createDirectories(layer);
        Files.writeString(layer.resolve("mod.info"), """
                id=%s
                name=%s
                jarPlugins=%s
                """.formatted(id, name, jarPlugins), StandardCharsets.UTF_8);
        for (String jar : jars) {
            Files.createFile(layer.resolve(jar));
        }
    }

    private static void writeMod(
            Path modsRoot,
            String folder,
            String version,
            String id,
            String jarPlugins,
            String... jars
    ) throws IOException {
        writeModLayer(modsRoot.resolve(folder).resolve(version), id, folder, jarPlugins, jars);
    }

    private static String clientModList(List<String> modIds) {
        StringBuilder text = new StringBuilder("mods\n{\n");
        for (String modId : modIds) {
            text.append("    mod = ").append(modId).append(",\n");
        }
        text.append("}\n");
        return text.toString();
    }
}
