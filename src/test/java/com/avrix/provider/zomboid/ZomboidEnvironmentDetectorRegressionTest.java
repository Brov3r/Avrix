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
 * Regression tests for launch-config mainClass normalization with a class-file suffix.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidEnvironmentDetectorRegressionTest {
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

    @Test
    void shouldDetectServerFromDotSeparatedMainClassWithClassSuffix(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("ProjectZomboid64.json"),
                "{\"mainClass\": \"zombie.network.GameServer.class\"}", StandardCharsets.UTF_8);

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    void shouldDetectClientFromSlashSeparatedMainClassWithClassSuffix(@TempDir Path tempDir) throws Exception {
        Files.createFile(tempDir.resolve("StartServer64.bat"));
        Files.writeString(tempDir.resolve("ProjectZomboid64.json"),
                "{\"mainClass\": \"zombie/gamestates/MainScreenState.class\"}", StandardCharsets.UTF_8);

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.CLIENT);
    }
}
