package com.avrix.provider.zomboid;

import com.avrix.core.KnotClassLoader;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.PrintStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lifecycle tests for process-wide state managed by {@link ZomboidGameProvider}.
 */
@DisplayName("ZomboidGameProvider Lifecycle Tests")
@Isolated("Mutates process streams, system properties and the provider logger")
class ZomboidGameProviderLifecycleTest {

    @TempDir
    private Path tempDir;

    private String originalUserDir;
    private String originalJavaLibraryPath;
    private String originalLwjglLibraryPath;
    private String originalGameDir;
    private String originalZomboidDir;
    private String originalEnvironment;
    private String originalCacheDirectory;
    private PrintStream originalOut;
    private PrintStream originalErr;

    @AfterEach
    void tearDown() {
        restoreProperty("user.dir", originalUserDir);
        restoreProperty("java.library.path", originalJavaLibraryPath);
        restoreProperty("org.lwjgl.librarypath", originalLwjglLibraryPath);
        restoreProperty("avrix.game.dir", originalGameDir);
        restoreProperty("zomboid.dir", originalZomboidDir);
        restoreProperty("avrix.environment", originalEnvironment);
        restoreProperty(ZomboidConstants.CACHE_DIR_PROPERTY, originalCacheDirectory);
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    @DisplayName("Should not clear system properties when closed before initialization")
    void shouldNotClearPropertiesWhenClosedBeforeInitialization() {
        new ZomboidGameProvider().close();

        assertThat(System.getProperty("user.dir")).isEqualTo(originalUserDir);
        assertThat(System.getProperty("java.library.path")).isEqualTo(originalJavaLibraryPath);
        assertThat(System.getProperty("org.lwjgl.librarypath")).isEqualTo(originalLwjglLibraryPath);
    }

    @Test
    @DisplayName("Should restore system properties after a successful initialization")
    void shouldRestorePropertiesAfterSuccessfulInitialization() throws Exception {
        Path gameDirectory = createClientDirectory();
        System.setProperty("avrix.game.dir", gameDirectory.toString());

        try (KnotClassLoader classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.init(classLoader);
                assertThat(System.getProperty("user.dir")).isEqualTo(originalUserDir);
                assertThatThrownBy(provider::beforeLaunch)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Change directory to the game root");
                assertThat(gameDirectory.resolve(ZomboidConstants.RUNTIME_MARKER_NAME)).doesNotExist();
                assertThat(tempDir.resolve("cache")).doesNotExist();
            } finally {
                provider.close();
            }
        }

        assertThat(System.getProperty("user.dir")).isEqualTo(originalUserDir);
        assertThat(System.getProperty("java.library.path")).isEqualTo(originalJavaLibraryPath);
        assertThat(System.getProperty("org.lwjgl.librarypath")).isEqualTo(originalLwjglLibraryPath);
    }

    @Test
    @DisplayName("Should roll back captured state when initialization fails")
    void shouldRollBackStateWhenInitializationFails() throws Exception {
        Path gameDirectory = createClientDirectory();
        System.setProperty("avrix.game.dir", gameDirectory.toString());

        try (KnotClassLoader classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider() {
                /**
                 * Simulates classpath failure after provider properties have been applied.
                 *
                 * @return no result because this fixture always throws
                 * @throws IllegalStateException always
                 */
                @Override
                public List<Path> getJavaLibsPath() {
                    throw new IllegalStateException("simulated library failure");
                }
            };

            try {
                assertThatThrownBy(() -> provider.init(classLoader))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("simulated library failure");
                assertThat(System.getProperty("java.library.path")).isEqualTo(originalJavaLibraryPath);
                assertThat(System.getProperty("org.lwjgl.librarypath")).isEqualTo(originalLwjglLibraryPath);
            } finally {
                provider.close();
            }
        }

        assertThat(System.getProperty("user.dir")).isEqualTo(originalUserDir);
        assertThat(System.getProperty("java.library.path")).isEqualTo(originalJavaLibraryPath);
        assertThat(System.getProperty("org.lwjgl.librarypath")).isEqualTo(originalLwjglLibraryPath);
    }

    @Test
    @DisplayName("Should fall back to zomboid.dir when avrix.game.dir is blank")
    void shouldFallBackToAlternativeDirectoryProperty() throws Exception {
        Path gameDirectory = createClientDirectory();
        System.setProperty("avrix.game.dir", " ");
        System.setProperty("zomboid.dir", gameDirectory.toString());

        ZomboidGameProvider provider = new ZomboidGameProvider();

        assertThat(provider.getLaunchDirectory())
                .isEqualTo(gameDirectory.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("Should restore standard streams after stream redirection is closed")
    void shouldRestoreStandardStreamsOnClose() throws Exception {
        Path gameDirectory = createClientDirectory();
        System.setProperty("avrix.game.dir", gameDirectory.toString());

        try (KnotClassLoader classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            ZomboidGameProvider provider = new ZomboidGameProvider();
            try {
                provider.init(classLoader);
                provider.redirectSystemStreamsToLogger();
                assertThat(System.out).isNotSameAs(originalOut);
                assertThat(System.err).isNotSameAs(originalErr);
            } finally {
                provider.close();
            }
        }

        assertThat(System.out).isSameAs(originalOut);
        assertThat(System.err).isSameAs(originalErr);
    }

    private Path createClientDirectory() throws Exception {
        Path gameDirectory = Files.createDirectories(tempDir.resolve("game"));
        Files.createFile(gameDirectory.resolve("ProjectZomboid64.exe"));
        return gameDirectory;
    }

    /** Verifies that the provider preserves complete stdout and stderr lines across print calls. */
    @Test
    public void shouldRedirectCompleteLinesAndFlushRemainderOnClose() {
        var provider = new ZomboidGameProvider();
        Logger logger = (Logger) LoggerFactory.getLogger(ZomboidGameProvider.class);
        Level previousLevel = logger.getLevel();
        boolean previousAdditive = logger.isAdditive();
        logger.setLevel(Level.INFO);
        logger.setAdditive(false);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        try {
            provider.redirectSystemStreamsToLogger();
            logger.addAppender(appender);
            System.out.print("stdout ");
            System.err.print("stderr ");
            assertThat(appender.list).isEmpty();
            System.out.println("line");
            System.err.println("line");
            System.out.print("tail");
            provider.close();
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactly("stdout line", "stderr line", "tail");
        } finally {
            provider.close();
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            logger.setAdditive(previousAdditive);
            appender.stop();
        }
    }

    @BeforeEach
    void captureSystemState() {
        originalUserDir = System.getProperty("user.dir");
        originalJavaLibraryPath = System.getProperty("java.library.path");
        originalLwjglLibraryPath = System.getProperty("org.lwjgl.librarypath");
        originalGameDir = System.getProperty("avrix.game.dir");
        originalZomboidDir = System.getProperty("zomboid.dir");
        originalEnvironment = System.getProperty("avrix.environment");
        originalCacheDirectory = System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY);
        originalOut = System.out;
        originalErr = System.err;
        System.setProperty("avrix.environment", "client");
        System.setProperty(ZomboidConstants.CACHE_DIR_PROPERTY, tempDir.resolve("cache").toString());
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
