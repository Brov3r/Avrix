package com.avrix.plugins;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import com.avrix.utils.PluginIdentifiers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import test.loader.TestGameProvider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies isolated storage mappings, legacy diagnostics and icon URI wiring through the manager.
 */
class DefaultPluginManagerStorageSafetyTest {
    @TempDir
    private Path tempDir;

    private KnotClassLoader classLoader;
    private DefaultPluginManager manager;

    @AfterEach
    void tearDown() throws IOException {
        try {
            if (manager != null) {
                manager.close();
            }
        } finally {
            if (classLoader != null) {
                classLoader.close();
            }
        }
    }

    @Test
    void shouldKeepTrailingDotIdentifiersPhysicallyIsolatedAndLazy() throws IOException {
        Path root = tempDir.resolve("plugins");
        createManager(LoaderConfig.defaults().withPluginsDirectory(root));
        List<String> ids = List.of("alpha", "alpha.", "alpha..");
        for (int i = 0; i < ids.size(); i++) {
            createArchive(root.resolve("plugin-" + i + ".jar"), ids.get(i), Constants.PLUGIN_ICON_NAME);
        }

        manager.loadPlugins();

        for (String id : ids) {
            assertThat(manager.getPlugins().get(id).dataDirectory()).doesNotExist();
        }
        Path first = manager.getPlugins().get("alpha").getDataDirectory().orElseThrow();
        Path second = manager.getPlugins().get("alpha.").getDataDirectory().orElseThrow();
        Path third = manager.getPlugins().get("alpha..").getDataDirectory().orElseThrow();
        assertThat(first).isEqualTo(root.resolve("alpha").toAbsolutePath().normalize());
        assertThat(Files.isSameFile(first, second)).isFalse();
        assertThat(Files.isSameFile(second, third)).isFalse();
        assertThat(Files.isSameFile(first, third)).isFalse();
        Files.writeString(second.resolve("state.txt"), "alpha-dot");
        assertThat(first.resolve("state.txt")).doesNotExist();
        assertThat(third.resolve("state.txt")).doesNotExist();
        assertThat(second.resolve("state.txt")).hasContent("alpha-dot");
    }

    @ParameterizedTest
    @ValueSource(strings = {"test.jar", "disabled.txt", "con", "aux.txt", "prn", "nul",
            "com1", "com9.log", "lpt1", "lpt9.txt"})
    void shouldMapConflictingIdsBeforeAnyDataAccess(String id) throws IOException {
        Path root = tempDir.resolve("plugins");
        createManager(LoaderConfig.defaults().withPluginsDirectory(root));
        Path archive = createArchive(root.resolve("test.jar"), id, Constants.PLUGIN_ICON_NAME);
        Files.writeString(root.resolve(Constants.DISABLED_PLUGINS_FILE_NAME), "# no disabled plugins\n");

        manager.loadPlugins();

        PluginData loaded = manager.getPlugins().get(id);
        assertThat(loaded).isNotNull();
        Path mapped = loaded.dataDirectory();
        assertThat(mapped).isNotEqualTo(root.resolve(id).toAbsolutePath().normalize()).doesNotExist();
        assertThat(mapped.getParent()).doesNotExist();
        assertThat(PluginIdentifiers.isValid(mapped.getParent().getFileName().toString())).isFalse();
        assertThat(loaded.getDataDirectory()).contains(mapped);
        assertThat(mapped).isDirectory();
        assertThat(archive).isRegularFile();
        assertThat(root.resolve(Constants.DISABLED_PLUGINS_FILE_NAME)).isRegularFile();
    }

    @Test
    void shouldReserveConfiguredArchiveSuffixEvenBeforeArchiveAppears() throws IOException {
        Path root = tempDir.resolve("plugins");
        LoaderConfig defaults = LoaderConfig.defaults();
        LoaderConfig config = new LoaderConfig(root, defaults.metadataFileName(), ".MOD",
                defaults.pluginIconName(), defaults.providerId(), Environment.BOTH, false, false);
        createManager(config);
        createArchive(root.resolve("source.mod"), "future.mod", Constants.PLUGIN_ICON_NAME);

        manager.loadPlugins();

        Path mapped = manager.getPlugins().get("future.mod").getDataDirectory().orElseThrow();
        Path futureArchive = root.resolve("future.mod");
        assertThat(mapped).isNotEqualTo(futureArchive.toAbsolutePath().normalize());
        createArchive(futureArchive, "other", Constants.PLUGIN_ICON_NAME);
        assertThat(futureArchive).isRegularFile();
        assertThat(PluginDataDirectories.resolve(root, "future.mod", config.pluginExtension())).isEqualTo(mapped);
        assertThat(PluginDataDirectories.resolve(root, "regular", config.pluginExtension()))
                .isEqualTo(root.resolve("regular").toAbsolutePath().normalize());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conifer", "auxiliary", "com10", "lpt10", "alpha.beta", "test.jar.bak", "avrix-data"})
    void shouldPreserveOrdinaryIdsNearReservedNames(String id) {
        Path root = tempDir.resolve("plugins");

        assertThat(PluginDataDirectories.resolve(root, id, ".mod"))
                .isEqualTo(root.resolve(id).toAbsolutePath().normalize());
        assertThat(root).doesNotExist();
    }

    @Test
    void shouldWarnAboutLegacyDataWithoutMigratingOrCreatingMappedStorage() throws IOException {
        Path root = tempDir.resolve("plugins");
        createManager(LoaderConfig.defaults().withPluginsDirectory(root));
        Path legacy = Files.createDirectory(root.resolve("disabled.txt"));
        Files.writeString(legacy.resolve("state.txt"), "legacy");
        createArchive(root.resolve("source.jar"), "disabled.txt", Constants.PLUGIN_ICON_NAME);
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultPluginManager.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            manager.loadPlugins();

            Path mapped = manager.getPlugins().get("disabled.txt").dataDirectory();
            assertThat(mapped).doesNotExist();
            assertThat(mapped.getParent()).doesNotExist();
            assertThat(legacy.resolve("state.txt")).hasContent("legacy");
            assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("Plugin [disabled.txt]", legacy.toString(), mapped.toString(),
                            "No data is migrated automatically"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void shouldWarnWhenTrailingDotLegacyPathAliasesOrdinaryWindowsStorage() throws IOException {
        Path root = tempDir.resolve("plugins");
        createManager(LoaderConfig.defaults().withPluginsDirectory(root));
        Path ordinary = Files.createDirectory(root.resolve("alpha"));
        Files.writeString(ordinary.resolve("state.txt"), "ordinary");
        createArchive(root.resolve("source.jar"), "alpha.", Constants.PLUGIN_ICON_NAME);
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultPluginManager.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            manager.loadPlugins();

            PluginData loaded = manager.getPlugins().get("alpha.");
            assertThat(loaded.dataDirectory()).doesNotExist();
            assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("Plugin [alpha.]", "No data is migrated automatically"));
            Path mapped = loaded.getDataDirectory().orElseThrow();
            assertThat(Files.isSameFile(ordinary, mapped)).isFalse();
            assertThat(mapped.resolve("state.txt")).doesNotExist();
            assertThat(ordinary.resolve("state.txt")).hasContent("ordinary");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void shouldLeaveDisabledListNameAvailableWhenStorageIsCreatedFirst() throws IOException {
        Path root = tempDir.resolve("plugins");
        LoaderConfig config = LoaderConfig.defaults().withPluginsDirectory(root);
        createManager(config);
        createArchive(root.resolve("source.jar"), "disabled.txt", Constants.PLUGIN_ICON_NAME);
        manager.loadPlugins();

        Path mapped = manager.getPlugins().get("disabled.txt").getDataDirectory().orElseThrow();
        Files.writeString(root.resolve(Constants.DISABLED_PLUGINS_FILE_NAME), "disabled.txt\n");

        assertThat(mapped).isDirectory();
        assertThat(new PluginScanner(config).readDisabledPlugins()).containsExactly("disabled.txt");
    }

    @Test
    void shouldOpenManagerIconUriFromBangPathAndReleaseArchive() throws IOException {
        Path root = tempDir.resolve("mods!").resolve("space кириллица #%!");
        LoaderConfig defaults = LoaderConfig.defaults();
        String iconName = "assets/icon #%.png";
        createManager(new LoaderConfig(root, defaults.metadataFileName(), defaults.pluginExtension(),
                iconName, defaults.providerId(), Environment.BOTH, false, false));
        Path archive = createArchive(root.resolve("source!.jar"), "icon-test", iconName);

        manager.loadPlugins();

        PluginData loaded = manager.getPlugins().get("icon-test");
        URI icon = loaded.getPluginIconURI().orElseThrow();
        assertThat(icon).isEqualTo(loaded.getResourceURI(iconName).orElseThrow());
        try (InputStream input = loaded.openIconStream().orElseThrow()) {
            assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("ICON");
        }
        Path moved = root.resolve("moved.jar");
        Files.move(archive, moved);
        assertThat(moved).isRegularFile();
    }

    private void createManager(LoaderConfig config) throws IOException {
        classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        manager = new DefaultPluginManager(config.withEnvironment(Environment.BOTH), classLoader,
                new TestGameProvider(), new DefaultLoaderProvider(), mixin -> {
                }, new PluginScanner(config), new PluginManifestParser());
        manager.init();
    }

    private static Path createArchive(Path archive, String id, String iconName) throws IOException {
        Files.createDirectories(archive.getParent());
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry(Constants.METADATA_NAME));
            output.write(("schema: 1\nid: " + id + "\nname: Storage test\nversion: 1.0.0\n")
                    .getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new JarEntry(iconName));
            output.write("ICON".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return archive;
    }
}
