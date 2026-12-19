package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Covers provider-owned configuration, archive selection and repeated initialization. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidGameProviderRuntimeStateRegressionTest {
    @TempDir
    private Path directory;

    private final Map<String, String> originalProperties = new HashMap<>();

    @BeforeEach
    void captureProperties() throws Exception {
        for (String key : List.of("avrix.game.dir", "avrix.environment",
                ZomboidConstants.CACHE_DIR_PROPERTY, ZomboidConstants.SERVER_NAME_PROPERTY)) {
            originalProperties.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
        System.setProperty("avrix.game.dir", directory.toString());
        System.setProperty("avrix.environment", "client");
        Files.createFile(directory.resolve("ProjectZomboid64.exe"));
    }

    @AfterEach
    void restoreProperties() {
        originalProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRestoreTheFirstConfigureSnapshotEvenWithoutInit(boolean initiallyPresent) {
        String initialCache = initiallyPresent ? directory.resolve("original-cache").toString() : null;
        String initialServer = initiallyPresent ? "original-server" : null;
        if (initiallyPresent) {
            System.setProperty(ZomboidConstants.CACHE_DIR_PROPERTY, initialCache);
            System.setProperty(ZomboidConstants.SERVER_NAME_PROPERTY, initialServer);
        }
        ZomboidGameProvider provider = new ZomboidGameProvider();
        try {
            provider.configure(new String[]{"-cachedir=" + directory.resolve("first"), "-servername", "first"});
            provider.configure(new String[]{"-cachedir=" + directory.resolve("second"), "-servername=second"});
            assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isEqualTo("second");
        } finally {
            provider.close();
        }
        assertThat(System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY)).isEqualTo(initialCache);
        assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isEqualTo(initialServer);
        ZomboidGameProvider next = new ZomboidGameProvider();
        try {
            next.configure(new String[0]);
            assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isEqualTo(initialServer);
        } finally {
            next.close();
        }
    }

    @Test
    void shouldRestoreConfigureSnapshotAfterInitializedClose() throws Exception {
        String initialCache = directory.resolve("initial-cache").toString();
        System.setProperty(ZomboidConstants.CACHE_DIR_PROPERTY, initialCache);
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.configure(new String[]{"-cachedir=" + directory.resolve("session"), "-servername=temporary"});
                provider.init(loader);
            } finally {
                provider.close();
            }
        }
        assertThat(System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY)).isEqualTo(initialCache);
        assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isNull();
    }

    @Test
    void shouldRestoreConfigureStateWhenInitializationRollsBack() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider() {
                /**
                 * Simulates an initialization failure after process properties have been applied.
                 *
                 * @return no result because this fixture always throws
                 * @throws IllegalStateException always
                 */
                @Override
                public List<Path> getJavaLibsPath() {
                    throw new IllegalStateException("Synthetic classpath failure");
                }
            };
            try {
                provider.configure(new String[]{"-cachedir=" + directory.resolve("failed"), "-servername=failed"});
                assertThatThrownBy(() -> provider.init(loader))
                        .isInstanceOf(IllegalStateException.class).hasMessage("Synthetic classpath failure");
                assertThat(System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY)).isNull();
                assertThat(System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY)).isNull();
            } finally {
                provider.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = Environment.class, names = {"CLIENT", "SERVER"})
    void shouldResolveVersionFromTheSelectedClasspathOnly(Environment environment) throws Exception {
        Path serverDirectory = Files.createDirectories(directory.resolve("java"));
        Path clientArchive = VersionJarFixture.createGameArchive(directory, 42, 1, "", 2, "aaaaaaa");
        Path serverArchive = VersionJarFixture.createGameArchive(serverDirectory, 99, 8, "", 7, "bbbbbbb");
        System.setProperty("avrix.environment", environment.getValue());
        ZomboidGameProvider provider = new ZomboidGameProvider();
        try {
            assertThat(provider.getEnvironment()).isEqualTo(environment);
            assertThat(provider.getJavaLibsPath()).containsExactly(
                    environment == Environment.CLIENT ? clientArchive : serverArchive);
            assertThat(provider.getNormalizedVersion())
                    .isEqualTo(environment == Environment.CLIENT ? "42.1.2" : "99.8.7");
        } finally {
            provider.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Environment.class, names = {"CLIENT", "SERVER"})
    void shouldNotFallBackToAnArchiveOutsideTheSelectedClasspath(Environment environment) throws Exception {
        Path serverDirectory = Files.createDirectories(directory.resolve("java"));
        Path unselected = environment == Environment.CLIENT ? serverDirectory : directory;
        VersionJarFixture.createGameArchive(unselected, 99, 8, "", 7, "bbbbbbb");
        System.setProperty("avrix.environment", environment.getValue());
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.init(loader);
                assertThat(provider.getJavaLibsPath()).isEmpty();
                assertThat(provider.getNormalizedVersion()).isEqualTo("0.0.0");
            } finally {
                provider.close();
            }
        }
    }

    @Test
    void shouldPrepareGameAndPluginMetadataWithoutRequestingGameClasses() throws Exception {
        VersionJarFixture.createPatchedGameArchive(directory, 42, 23, 1, "", 7, "abcdef1234");
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader()) {
            /**
             * Guards against early game class resolution, including loads without initialization.
             *
             * @param name requested binary name
             * @param resolve whether to link the class
             * @return the requested non-game class
             * @throws ClassNotFoundException if the loader cannot find the class
             * @throws AssertionError if the provider requests a game class
             */
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("zombie.")) {
                    throw new AssertionError("Premature game class load: " + name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.configure(new String[]{"-cachedir=" + directory.resolve("cache")});
                provider.init(loader);
                assertThat(provider.getMetadata().version()).isEqualTo("42.23.1");
                assertThat(provider.getRawVersion()).isEqualTo("42.23.1 abcdef1234");
                assertThat(provider.getPluginSources(true)).hasSize(1);
                provider.createApprovalGate(provider.getCacheRoot(), provider.getEnvironment());
            } finally {
                provider.close();
            }
        }
    }

    @Test
    void shouldRejectRebindingWithoutReplacingTheInitializedLoader() throws Exception {
        Path archive = VersionJarFixture.createGameArchive(directory, 42, 1, "", 2, "aaaaaaa");
        try (KnotClassLoader first = new KnotClassLoader(new URL[0], getClass().getClassLoader());
                KnotClassLoader second = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.init(first);
                provider.init(first);
                assertThatThrownBy(() -> provider.init(second))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("cannot switch classloaders");
                provider.init(first);
                assertThat(first.getURLs()).containsExactly(archive.toUri().toURL());
                assertThat(second.getURLs()).isEmpty();
            } finally {
                provider.close();
            }
        }
    }
}
