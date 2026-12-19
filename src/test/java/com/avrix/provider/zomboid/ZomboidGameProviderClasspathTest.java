package com.avrix.provider.zomboid;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for Project Zomboid classpath discovery.
 */
@DisplayName("ZomboidGameProvider Classpath Tests")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidGameProviderClasspathTest {

    @TempDir
    private Path tempDir;

    private String previousGameDir;
    private String previousEnvironment;

    @BeforeEach
    void isolateEnvironment() {
        previousGameDir = System.getProperty("avrix.game.dir");
        previousEnvironment = System.getProperty("avrix.environment");
        System.setProperty("avrix.environment", "client");
    }

    @AfterEach
    void tearDown() {
        if (previousEnvironment == null) {
            System.clearProperty("avrix.environment");
        } else {
            System.setProperty("avrix.environment", previousEnvironment);
        }
        if (previousGameDir == null) {
            System.clearProperty("avrix.game.dir");
        } else {
            System.setProperty("avrix.game.dir", previousGameDir);
        }
    }

    @Test
    @DisplayName("Should list client JARs in deterministic name order")
    void shouldListClientJarsInNameOrder() throws Exception {
        Files.createFile(tempDir.resolve("ProjectZomboid64.exe"));
        Files.createFile(tempDir.resolve("z-library.jar"));
        Files.createFile(tempDir.resolve("a-library.jar"));
        Files.writeString(tempDir.resolve("readme.txt"), "ignored");

        useGameDirectory(tempDir);
        List<String> jars = new ZomboidGameProvider().getJavaLibsPath().stream()
                .map(path -> path.getFileName().toString())
                .toList();

        assertThat(jars).containsExactly("a-library.jar", "z-library.jar");
    }

    @Test
    @DisplayName("Should return an empty classpath when no JARs exist")
    void shouldReturnEmptyClasspath() throws Exception {
        Files.createFile(tempDir.resolve("ProjectZomboid64.exe"));
        useGameDirectory(tempDir);

        assertThat(new ZomboidGameProvider().getJavaLibsPath()).isEmpty();
    }

    private void useGameDirectory(Path directory) {
        System.setProperty("avrix.game.dir", directory.toAbsolutePath().toString());
    }
}
