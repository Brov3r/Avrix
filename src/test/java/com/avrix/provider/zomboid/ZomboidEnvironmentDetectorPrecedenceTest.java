package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that an explicit launch configuration wins over conflicting marker and script signals.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidEnvironmentDetectorPrecedenceTest {
    private String previousEnvironment;

    @BeforeEach
    void isolateEnvironment() {
        previousEnvironment = System.getProperty("avrix.environment");
        // Do not allow a host property or AVRIX_ENVIRONMENT to override the file-based fixture.
        System.setProperty("avrix.environment", "test-detect-from-fixture");
    }

    @AfterEach
    void restoreEnvironment() {
        if (previousEnvironment == null) {
            System.clearProperty("avrix.environment");
        } else {
            System.setProperty("avrix.environment", previousEnvironment);
        }
    }

    /**
     * Selects CLIENT from the launch config even when a server script and server marker are present.
     *
     * @param tempDir temporary game directory
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldPreferClientLaunchConfig(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("ProjectZomboid64.json"),
                "{\"mainClass\": \"zombie/gamestates/mainscreenstate\"}", StandardCharsets.UTF_8);
        Path serverScript = tempDir.resolve("StartServerCustom.bat");
        Files.writeString(serverScript,
                "java -cp projectzomboid.jar zombie.network.GameServer", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("StartServer64.bat"), "", StandardCharsets.UTF_8);
        assertThat(Files.readString(serverScript, StandardCharsets.UTF_8)).contains("zombie.network.GameServer");

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.CLIENT);
    }

    /**
     * Selects SERVER from the launch config even when a client executable marker is present.
     *
     * @param tempDir temporary game directory
     * @throws Exception if fixture setup fails
     */
    @Test
    void shouldPreferServerLaunchConfig(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("ProjectZomboid64.json"),
                "{\"mainClass\": \"zombie/network/gameserver\"}", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("projectzomboid64.exe"), "", StandardCharsets.UTF_8);

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }
}
