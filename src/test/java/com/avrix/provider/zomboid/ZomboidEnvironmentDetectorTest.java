package com.avrix.provider.zomboid;

import com.avrix.core.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link ZomboidEnvironmentDetector}.
 */
@DisplayName("ZomboidEnvironmentDetector Tests")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ZomboidEnvironmentDetectorTest {

    @TempDir
    private Path tempDir;

    private String previousEnvironment;

    @BeforeEach
    void isolateEnvironment() {
        previousEnvironment = System.getProperty("avrix.environment");
        // A nonblank ignored value bypasses external AVRIX_ENVIRONMENT without selecting either topology.
        System.setProperty("avrix.environment", "test-detect-from-fixture");
    }

    @AfterEach
    void tearDown() {
        if (previousEnvironment == null) {
            System.clearProperty("avrix.environment");
        } else {
            System.setProperty("avrix.environment", previousEnvironment);
        }
    }

    @Test
    @DisplayName("Should detect a Linux server by start-server.sh")
    void shouldDetectLinuxServerByStartScript() throws Exception {
        Files.createFile(tempDir.resolve("start-server.sh"));

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should detect a Linux client by its shell launcher")
    void shouldDetectLinuxClientByShellLauncher() throws Exception {
        Path install = Files.createDirectory(tempDir.resolve("pzserver"));
        Files.createFile(install.resolve("ProjectZomboid64.sh"));

        Environment environment = new ZomboidEnvironmentDetector().detect(install);

        assertThat(environment).isEqualTo(Environment.CLIENT);
    }

    @Test
    @DisplayName("Should detect a macOS client by its application bundle")
    void shouldDetectMacClientByApplicationBundle() throws Exception {
        Path install = Files.createDirectory(tempDir.resolve("pzserver"));
        Path bundle = install.resolve("Project Zomboid.app");
        Files.createDirectories(bundle.resolve("Contents"));
        Files.createFile(bundle.resolve("Contents").resolve("Info.plist"));

        Environment environment = new ZomboidEnvironmentDetector().detect(install);

        assertThat(environment).isEqualTo(Environment.CLIENT);
    }

    @Test
    @DisplayName("Should detect the server from an escaped mainClass value")
    void shouldDetectServerFromEscapedMainClass() throws Exception {
        Files.writeString(
                tempDir.resolve("ProjectZomboid64.json"),
                "{\"mainClass\":\"zombie\\/network\\/GameServer\"}"
        );

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should detect the server from a custom StartServer script content")
    void shouldDetectServerFromCustomStartScriptContent() throws Exception {
        Files.writeString(
                tempDir.resolve("StartServerCustom.bat"),
                "\"jre64/bin/java.exe\" -cp java/projectzomboid.jar zombie.network.GameServer"
        );

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should not treat ProjectZomboidServer.bat as a dedicated server marker")
    void shouldNotTreatClientServerScriptAsDedicatedServer() throws Exception {
        Files.writeString(
                tempDir.resolve("ProjectZomboidServer.bat"),
                "\"jre64/bin/java.exe\" -cp projectzomboid.jar zombie.network.GameServer"
        );
        Files.createFile(tempDir.resolve("projectzomboid.jar"));
        Files.createDirectories(tempDir.resolve("jre64"));

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.CLIENT);
    }

    @Test
    @DisplayName("Should fall back to the pzserver directory name")
    void shouldFallBackToPzServerDirectoryName() throws Exception {
        Path serverDirectory = tempDir.resolve("pzserver");
        Files.createDirectories(serverDirectory);

        Environment environment = new ZomboidEnvironmentDetector().detect(serverDirectory);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should match marker files without regard to case")
    void shouldMatchMarkerFilesIgnoringCase() throws Exception {
        Files.createFile(tempDir.resolve("STARTSERVER64.BAT"));

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should honor an explicit environment override")
    void shouldHonorExplicitEnvironmentOverride() throws Exception {
        System.setProperty("avrix.environment", "server");
        Files.createFile(tempDir.resolve("ProjectZomboid64.exe"));

        Environment environment = new ZomboidEnvironmentDetector().detect(tempDir);

        assertThat(environment).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should detect a client from the Steam app manifest")
    void shouldDetectClientFromSteamManifest() throws Exception {
        Path install = tempDir.resolve("steamapps").resolve("common").resolve("pzserver");
        Files.createDirectories(install);
        ZomboidEnvironmentDetector detector = new ZomboidEnvironmentDetector();
        assertThat(detector.detect(install)).isEqualTo(Environment.SERVER);
        Files.writeString(
                tempDir.resolve("steamapps").resolve("appmanifest_108600.acf"),
                "\"AppState\"\n{\n\t\"installdir\"\t\t\"pzserver\"\n}\n"
        );

        assertThat(detector.detect(install)).isEqualTo(Environment.CLIENT);
    }

    @Test
    @DisplayName("Should detect a server from the Steam app manifest")
    void shouldDetectServerFromSteamManifest() throws Exception {
        Path install = tempDir.resolve("steamapps").resolve("common").resolve("ProjectZomboid");
        Files.createDirectories(install);
        ZomboidEnvironmentDetector detector = new ZomboidEnvironmentDetector();
        assertThat(detector.detect(install)).isEqualTo(Environment.CLIENT);
        Files.writeString(
                tempDir.resolve("steamapps").resolve("appmanifest_380870.acf"),
                "\"AppState\"\n{\n\t\"installdir\"\t\t\"ProjectZomboid\"\n}\n"
        );

        assertThat(detector.detect(install)).isEqualTo(Environment.SERVER);
    }

    @Test
    @DisplayName("Should reject null paths in public detection helpers")
    void shouldRejectNullPaths() {
        ZomboidEnvironmentDetector detector = new ZomboidEnvironmentDetector();

        assertThatThrownBy(() -> detector.detect(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Launch directory");
        assertThatThrownBy(() -> detector.hasClientMarker(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Launch directory");
        assertThatThrownBy(() -> detector.hasServerMarker(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Launch directory");
        assertThatThrownBy(() -> ZomboidEnvironmentDetector.looksLikeClientLayout(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Launch directory");
        assertThatThrownBy(() -> ZomboidEnvironmentDetector.looksLikeServerLayout(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Launch directory");
        assertThatThrownBy(() -> ZomboidEnvironmentDetector.resolveMacBundleGameRoot(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Candidate path");
    }
}
