package com.avrix.provider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression tests for prioritizing server native subdirectories matching the current platform.
 */
class NativeLibraryLocatorRegressionTest {
    @TempDir
    private Path directory;

    @Test
    void shouldPrioritizeWindows64ServerNativeDirectoryAndKeepRemainingDirectories() throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path alpha = Files.createDirectories(natives.resolve("alpha"));
        Path linux64 = Files.createDirectories(natives.resolve("linux64"));
        Path win32 = Files.createDirectories(natives.resolve("win32"));
        Path win64 = Files.createDirectories(natives.resolve("win64"));
        Path zeta = Files.createDirectories(natives.resolve("zeta"));

        List<Path> paths = new NativeLibraryLocator("Windows 11", "amd64").locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                win64.toAbsolutePath().normalize(),
                alpha.toAbsolutePath().normalize(),
                linux64.toAbsolutePath().normalize(),
                win32.toAbsolutePath().normalize(),
                zeta.toAbsolutePath().normalize()
        );
    }

    @Test
    void shouldPrioritizeLinuxArm64ServerNativeDirectory() throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path linux64 = Files.createDirectories(natives.resolve("linux64"));
        Path linuxArm64 = Files.createDirectories(natives.resolve("linux-arm64"));
        Path win64 = Files.createDirectories(natives.resolve("win64"));

        List<Path> paths = new NativeLibraryLocator("Linux", "aarch64").locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                linuxArm64.toAbsolutePath().normalize(),
                linux64.toAbsolutePath().normalize(),
                win64.toAbsolutePath().normalize()
        );
    }

    @Test
    void shouldPrioritizeMacArm64AndGenericMacServerNativeDirectories() throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path mac64 = Files.createDirectories(natives.resolve("mac64"));
        Path macArm64 = Files.createDirectories(natives.resolve("macarm64"));
        Path macos = Files.createDirectories(natives.resolve("macos"));
        Path win64 = Files.createDirectories(natives.resolve("win64"));

        List<Path> paths = new NativeLibraryLocator("Mac OS X", "aarch64").locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                macArm64.toAbsolutePath().normalize(),
                macos.toAbsolutePath().normalize(),
                mac64.toAbsolutePath().normalize(),
                win64.toAbsolutePath().normalize()
        );
    }

    @Test
    void shouldPreserveOrderWhenOsNameIsDarwin() throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path alpha = Files.createDirectories(natives.resolve("alpha"));
        Path win64 = Files.createDirectories(natives.resolve("win64"));
        Path zeta = Files.createDirectories(natives.resolve("zeta"));

        List<Path> paths = new NativeLibraryLocator("Darwin", "amd64").locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                alpha.toAbsolutePath().normalize(),
                win64.toAbsolutePath().normalize(),
                zeta.toAbsolutePath().normalize()
        );
    }

    @ParameterizedTest
    @CsvSource({
            "Windows 10, x86, win32, windows-x86_64",
            "Linux, i686, linux32, linux-x86_64"
    })
    void shouldPrioritizeOnlyX86DirectoryWithoutPrioritizingForeignX64Alias(
            String osName, String osArch, String expectedName, String foreignAlias) throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path alpha = Files.createDirectories(natives.resolve("alpha"));
        Path expected = Files.createDirectories(natives.resolve(expectedName));
        Path alias = Files.createDirectories(natives.resolve(foreignAlias));

        List<Path> paths = new NativeLibraryLocator(osName, osArch).locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                expected.toAbsolutePath().normalize(),
                alpha.toAbsolutePath().normalize(),
                alias.toAbsolutePath().normalize()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "riscv64"})
    void shouldPreserveOrderForUnknownOrUnsupportedArchitecture(String osArch) throws Exception {
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Path alpha = Files.createDirectories(natives.resolve("alpha"));
        Path linux32 = Files.createDirectories(natives.resolve("linux32"));
        Path linux64 = Files.createDirectories(natives.resolve("linux64"));

        List<Path> paths = new NativeLibraryLocator("Linux", osArch).locate(directory, true);

        assertThat(paths).containsExactly(
                directory.toAbsolutePath().normalize(),
                natives.toAbsolutePath().normalize(),
                alpha.toAbsolutePath().normalize(),
                linux32.toAbsolutePath().normalize(),
                linux64.toAbsolutePath().normalize()
        );
    }
}
