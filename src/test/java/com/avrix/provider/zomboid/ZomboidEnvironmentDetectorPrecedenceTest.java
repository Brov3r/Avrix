package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that an explicit launch configuration wins over conflicting marker and script signals.
 */
class ZomboidEnvironmentDetectorPrecedenceTest {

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
        Files.writeString(tempDir.resolve("startserver64.bat"),
                "java -cp projectzomboid.jar zombie.network.GameServer", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("StartServer64.bat"), "", StandardCharsets.UTF_8);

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
