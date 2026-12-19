package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import com.avrix.api.PluginArchive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for Project Zomboid launch-argument handling.
 */
@DisplayName("ZomboidGameProvider Argument Unit Tests")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidGameProviderArgumentsTest {

    @TempDir
    private Path tempDir;

    private String originalCacheDirectory;
    private String originalServerName;
    private String originalGameDirectory;

    @BeforeEach
    void setUp() {
        originalCacheDirectory = System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY);
        originalServerName = System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY);
        originalGameDirectory = System.getProperty("avrix.game.dir");
        System.clearProperty(ZomboidConstants.CACHE_DIR_PROPERTY);
        System.clearProperty(ZomboidConstants.SERVER_NAME_PROPERTY);
        System.clearProperty("avrix.game.dir");
    }

    @AfterEach
    void tearDown() {
        restoreProperty(ZomboidConstants.CACHE_DIR_PROPERTY, originalCacheDirectory);
        restoreProperty(ZomboidConstants.SERVER_NAME_PROPERTY, originalServerName);
        restoreProperty("avrix.game.dir", originalGameDirectory);
    }

    @Test
    @DisplayName("Should keep the Avrix configuration inside the game directory")
    void shouldKeepConfigRootInsideGameDirectory() {
        System.setProperty("avrix.game.dir", tempDir.toString());
        ZomboidGameProvider provider = new ZomboidGameProvider();

        assertThat(provider.getConfigRoot())
                .isEqualTo(tempDir.resolve(".avrix").toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("Should parse and trim the cache directory override")
    void shouldParseCacheDirectory() {
        ZomboidGameProvider provider = new ZomboidGameProvider();
        Path cacheRoot = tempDir.resolve("PZ Data");

        provider.configure(new String[]{"-game", "-cachedir=  " + cacheRoot + "  ", "-debug"});

        assertThat(provider.getCacheRoot()).isEqualTo(cacheRoot.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("Should keep the last cache directory override")
    void shouldKeepLastCacheDirectory() {
        ZomboidGameProvider provider = new ZomboidGameProvider();

        provider.configure(new String[]{"-cachedir=first", "-cachedir=second"});

        assertThat(provider.getCacheRoot()).isEqualTo(Path.of("second").toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("Should parse the server name in both supported forms")
    void shouldParseServerName() {
        ZomboidGameProvider provider = new ZomboidGameProvider();

        provider.configure(new String[]{"-servername", "first-server"});
        assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isEqualTo("first-server");

        provider.configure(new String[]{"-servername=second-server"});
        assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isEqualTo("second-server");
    }

    @Test
    @DisplayName("Should ignore null and unrelated arguments")
    void shouldIgnoreUnrelatedArguments() {
        ZomboidGameProvider provider = new ZomboidGameProvider();

        provider.configure(new String[]{null, "-game", "--data"});

        assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isNull();
        assertThat(System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY)).isNull();
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    /**
     * Verifies discovery from a custom client cache directory.
     *
     * @throws IOException if fixture files cannot be created
     */
    @Test
    public void shouldDiscoverClientPluginsFromConfiguredCache() throws IOException {
        verifyCacheDiscovery(Environment.CLIENT);
    }

    /**
     * Verifies discovery from a custom server cache directory and named profile.
     *
     * @throws IOException if fixture files cannot be created
     */
    @Test
    public void shouldDiscoverServerPluginsFromConfiguredCache() throws IOException {
        verifyCacheDiscovery(Environment.SERVER);
    }

    private void verifyCacheDiscovery(Environment environment) throws IOException {
        Path cacheRoot = tempDir.resolve("custom profile");
        Path versionDirectory = Files.createDirectories(cacheRoot.resolve("mods").resolve("CustomMod").resolve("42"));
        Path archive = Files.createFile(versionDirectory.resolve("plugin.jar"));
        Files.writeString(versionDirectory.resolve("mod.info"), "id=custom-mod\njarPlugins=plugin.jar\n");
        if (environment == Environment.SERVER) {
            Path serverDirectory = Files.createDirectories(cacheRoot.resolve("Server"));
            Files.writeString(serverDirectory.resolve("custom-server.ini"), "Mods=custom-mod\n");
        } else {
            Files.writeString(cacheRoot.resolve("mods").resolve("default.txt"), "mods\n{\nmod = custom-mod,\n}\n");
        }

        ZomboidGameProvider provider = new ZomboidGameProvider() {
            /**
             * Keeps provider discovery rooted in the synthetic installation.
             *
             * @return fixture game directory
             */
            @Override
            public Path getLaunchDirectory() {
                return tempDir.resolve("game");
            }

            /**
             * Supplies the mod version independently of game bytecode.
             *
             * @return synthetic normalized version
             */
            @Override
            public String getNormalizedVersion() {
                return "42.0.0";
            }

            /**
             * Selects the active-mod configuration format under test.
             *
             * @return fixture execution environment
             */
            @Override
            public Environment getEnvironment() {
                return environment;
            }
        };
        provider.configure(new String[]{"-cachedir=" + cacheRoot, "-servername", "custom-server"});

        assertThat(provider.getPluginSources(false).getFirst().scanArchives())
                .extracting(PluginArchive::file).containsExactly(archive.toRealPath().toFile());
    }
}
