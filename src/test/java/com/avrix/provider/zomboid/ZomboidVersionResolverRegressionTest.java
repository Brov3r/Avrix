package com.avrix.provider.zomboid;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.provider.GameVersionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static com.avrix.provider.zomboid.VersionJarFixture.assignVersion;
import static com.avrix.provider.zomboid.VersionJarFixture.createVersionLayout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for preserving the game version when optional Git revision data cannot be read or parsed.
 */
@Isolated("Temporarily changes the version resolver logger")
class ZomboidVersionResolverRegressionTest {
    @TempDir
    private Path directory;

    @Test
    void shouldIgnoreCompatibilityVersionWrittenFirstWithoutGetters() throws Exception {
        Path archive = createVersionLayout(directory, null, null, init -> {
            assignVersion(init, "breakModGameVersion", 42, 0, 0, "");
            assignVersion(init, "gameVersion", 42, 23, 3, "");
        });
        assertThat(new ZomboidVersionResolver().resolve(archive).normalized()).isEqualTo("42.23.3");
    }

    @Test
    void shouldFollowRenamedFieldReadByGameAccessors() throws Exception {
        Path archive = createVersionLayout(directory, "release", "release", init -> {
            assignVersion(init, "gameVersion", 42, 21, 0, "");
            assignVersion(init, "release", 43, 2, 1, "+test");
            assignVersion(init, "breakModGameVersion", 43, 0, 0, "");
        });
        GameVersionInfo version = new ZomboidVersionResolver().resolve(archive);
        assertThat(version.normalized()).isEqualTo("43.2.1");
        assertThat(version.raw()).isEqualTo("43.2+test.1 abcdef1234");
    }

    @Test
    void shouldReadLiteralParseCallWithoutExecutingGameCode() throws Exception {
        Path archive = createVersionLayout(directory, null, "release", init -> {
            init.visitLdcInsn("43.1.5-beta");
            init.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/core/GameVersion", "parse",
                    "(Ljava/lang/String;)Lzombie/core/GameVersion;", false);
            init.visitFieldInsn(Opcodes.PUTSTATIC, "zombie/core/Core", "release", "Lzombie/core/GameVersion;");
        });
        GameVersionInfo version = new ZomboidVersionResolver().resolve(archive);
        assertThat(version.normalized()).isEqualTo("43.1.5");
        assertThat(version.suffix()).isEqualTo("-beta");
    }

    @Test
    void shouldWarnAndDiscardPatchAndRevisionWhenAccessorsDisagree() throws Exception {
        Path archive = createVersionLayout(directory, "gameVersion", "release", init -> {
            assignVersion(init, "gameVersion", 42, 22, 1, "");
            assignVersion(init, "release", 42, 23, 0, "");
        });
        Resolution result = resolveWithWarnings(() -> new ZomboidVersionResolver().resolve(archive));
        assertThat(result.version()).isEqualTo(GameVersionInfo.fallback());
        assertThat(result.warnings()).singleElement().satisfies(event ->
                assertThat(event.getFormattedMessage()).contains("Core", "0.0.0"));
    }

    @Test
    void shouldRejectMultipleAssignmentsToVersionField() throws Exception {
        Path archive = createVersionLayout(directory, "release", null, init -> {
            assignVersion(init, "release", 42, 23, 1, "");
            assignVersion(init, "release", 42, 23, 2, "");
        });
        assertThat(new ZomboidVersionResolver().resolve(archive)).isEqualTo(GameVersionInfo.fallback());
    }

    @Test
    void shouldRejectAConditionalVersionLiteral() throws Exception {
        Path archive = createVersionLayout(directory, "release", null, init -> {
            Label alternative = new Label();
            Label parse = new Label();
            init.visitLdcInsn("unstable");
            init.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "getBoolean", "(Ljava/lang/String;)Z",
                    false);
            init.visitJumpInsn(Opcodes.IFEQ, alternative);
            init.visitLdcInsn("43.0.1");
            init.visitJumpInsn(Opcodes.GOTO, parse);
            init.visitLabel(alternative);
            init.visitLdcInsn("42.23.0");
            init.visitLabel(parse);
            init.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/core/GameVersion", "parse",
                    "(Ljava/lang/String;)Lzombie/core/GameVersion;", false);
            init.visitFieldInsn(Opcodes.PUTSTATIC, "zombie/core/Core", "release", "Lzombie/core/GameVersion;");
        });
        assertThat(new ZomboidVersionResolver().resolve(archive)).isEqualTo(GameVersionInfo.fallback());
    }

    @Test
    void shouldNeverSubstituteCompatibilityVersionForAnUnknownInitializer() throws Exception {
        Path archive = createVersionLayout(directory, "release", null, init -> {
            init.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/core/Core", "computeVersion",
                    "()Lzombie/core/GameVersion;", false);
            init.visitFieldInsn(Opcodes.PUTSTATIC, "zombie/core/Core", "release", "Lzombie/core/GameVersion;");
            assignVersion(init, "breakModGameVersion", 42, 0, 1, "");
        });
        assertThat(new ZomboidVersionResolver().resolve(archive)).isEqualTo(GameVersionInfo.fallback());
    }

    @Test
    void shouldKeepGameVersionAndReportCorruptedGitRevisionBytecode() throws Exception {
        Path sourceDirectory = Files.createDirectories(directory.resolve("bytecode-source"));
        Path validArchive = VersionJarFixture.createGameArchive(sourceDirectory, 42, 21, "", 0, "4a0e9546ec");
        Path corruptedArchive = writeArchiveWithCorruptedGitVersion(validArchive);

        Resolution resolution = resolveWithWarnings(
                () -> new ZomboidVersionResolver().resolve(corruptedArchive));

        assertVersionPreserved(resolution.version());
        assertRevisionWarning(resolution.warnings());
    }

    @Test
    void shouldKeepGameVersionWhenGitRevisionDeflateIsCorrupted() throws Exception {
        Path sourceDirectory = Files.createDirectories(directory.resolve("deflate-source"));
        Path validArchive = VersionJarFixture.createGameArchive(sourceDirectory, 42, 21, "", 0, "4a0e9546ec");
        Path corruptedArchive = writeArchiveWithCorruptedGitDeflate(validArchive);
        assertThatThrownBy(() -> readArchiveEntry(corruptedArchive, "zombie/GitVersion.class"))
                .isInstanceOf(IOException.class);

        Resolution resolution = resolveWithWarnings(
                () -> new ZomboidVersionResolver().resolve(corruptedArchive));

        assertVersionPreserved(resolution.version());
        assertRevisionWarning(resolution.warnings());
    }

    @Test
    void shouldKeepGameVersionWhenClassLoaderGitRevisionReadFails() throws Exception {
        Path sourceDirectory = Files.createDirectories(directory.resolve("classloader-source"));
        Path validArchive = VersionJarFixture.createGameArchive(sourceDirectory, 42, 21, "", 0, "4a0e9546ec");
        byte[] coreBytes = readArchiveEntry(validArchive, "zombie/core/Core.class");
        ClassLoader loader = new ClassLoader(null) {
            /**
             * Returns class resources for the resolver, keeping the Git revision stream unreadable.
             *
             * @param name requested resource name
             * @return core class bytes, a closed stream for the optional Git revision class, or {@code null}
             */
            @Override
            public InputStream getResourceAsStream(String name) {
                if ("zombie/core/Core.class".equals(name)) {
                    return new ByteArrayInputStream(coreBytes);
                }
                if ("zombie/GitVersion.class".equals(name)) {
                    InputStream stream = InputStream.nullInputStream();
                    try {
                        stream.close();
                    } catch (IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                    return stream;
                }
                return null;
            }
        };

        Resolution resolution = resolveWithWarnings(
                () -> new ZomboidVersionResolver().resolve(loader));

        assertVersionPreserved(resolution.version());
        assertRevisionWarning(resolution.warnings());
    }

    private static Resolution resolveWithWarnings(Callable<GameVersionInfo> action) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ZomboidVersionResolver.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        try {
            logger.setLevel(Level.WARN);
            logger.addAppender(events);
            GameVersionInfo version = action.call();
            return new Resolution(version, List.copyOf(events.list));
        } finally {
            logger.detachAppender(events);
            logger.setLevel(previousLevel);
            events.stop();
        }
    }

    private static void assertVersionPreserved(GameVersionInfo version) {
        assertThat(version.major()).isEqualTo(42);
        assertThat(version.minor()).isEqualTo(21);
        assertThat(version.patch()).isZero();
        assertThat(version.suffix()).isEmpty();
        assertThat(version.revision()).isEmpty();
        assertThat(version.raw()).isEqualTo("42.21.0");
        assertThat(version.normalized()).isEqualTo("42.21.0");
    }

    private static void assertRevisionWarning(List<ILoggingEvent> warnings) {
        assertThat(warnings).hasSize(1);
        ILoggingEvent event = warnings.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage()).contains("Git revision");
        assertThat(event.getThrowableProxy()).isNotNull();
    }

    private Path writeArchiveWithCorruptedGitVersion(Path sourceArchive) throws Exception {
        Path corruptedArchive = directory.resolve("projectzomboid-bytecode.jar");
        try (JarFile jarFile = new JarFile(sourceArchive.toFile(), false);
                OutputStream outputStream = Files.newOutputStream(corruptedArchive);
                JarOutputStream target = new JarOutputStream(outputStream)) {
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                target.putNextEntry(new JarEntry(entry.getName()));
                if ("zombie/GitVersion.class".equals(entry.getName())) {
                    target.write(new byte[]{0, 1, 2, 3});
                } else {
                    try (InputStream inputStream = jarFile.getInputStream(entry)) {
                        inputStream.transferTo(target);
                    }
                }
                target.closeEntry();
            }
        }
        return corruptedArchive;
    }

    private Path writeArchiveWithCorruptedGitDeflate(Path sourceArchive) throws IOException {
        byte[] archiveBytes = Files.readAllBytes(sourceArchive);
        byte[] entryName = "zombie/GitVersion.class".getBytes(StandardCharsets.ISO_8859_1);
        int dataOffset = findLocalEntryDataOffset(archiveBytes, entryName);
        // Reserved deflate block type forces the ZIP reader to fail with IOException.
        archiveBytes[dataOffset] = (byte) 0xFF;
        archiveBytes[dataOffset + 1] = (byte) 0xFF;
        Path corruptedArchive = directory.resolve("projectzomboid-deflate.jar");
        Files.write(corruptedArchive, archiveBytes);
        return corruptedArchive;
    }

    private static int findLocalEntryDataOffset(byte[] archiveBytes, byte[] entryName) {
        for (int offset = 0; offset + 30 <= archiveBytes.length; offset++) {
            if (archiveBytes[offset] != 'P'
                    || archiveBytes[offset + 1] != 'K'
                    || archiveBytes[offset + 2] != 3
                    || archiveBytes[offset + 3] != 4) {
                continue;
            }
            int nameLength = readUnsignedShort(archiveBytes, offset + 26);
            int extraLength = readUnsignedShort(archiveBytes, offset + 28);
            int nameOffset = offset + 30;
            if (nameLength == entryName.length && matches(archiveBytes, nameOffset, entryName)) {
                return nameOffset + nameLength + extraLength;
            }
        }
        throw new IllegalStateException("Local JAR entry header was not found");
    }

    private static int readUnsignedShort(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
    }

    private static boolean matches(byte[] bytes, int offset, byte[] expected) {
        for (int index = 0; index < expected.length; index++) {
            if (bytes[offset + index] != expected[index]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readArchiveEntry(Path archive, String entryName) throws IOException {
        try (JarFile jarFile = new JarFile(archive.toFile(), false)) {
            JarEntry entry = jarFile.getJarEntry(entryName);
            try (InputStream inputStream = jarFile.getInputStream(entry)) {
                return inputStream.readAllBytes();
            }
        }
    }

    private record Resolution(GameVersionInfo version, List<ILoggingEvent> warnings) {
    }
}
