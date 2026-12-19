package com.avrix.provider.zomboid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Checks process and relative IO paths against the selected installation for one provider lifecycle. */
final class ZomboidWorkingDirectoryValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidWorkingDirectoryValidator.class);

    private Path verifiedRoot;
    private Object verifiedDirectoryKey;

    /** Discards the cached directory identity so the next launch checks relative IO again. */
    void reset() {
        verifiedRoot = null;
        verifiedDirectoryKey = null;
    }

    /**
     * Checks that Java and the process resolve relative game paths against the selected installation.
     *
     * @param installation game root selected by the provider
     * @throws IllegalStateException if the directory cannot be verified or the available checks disagree
     */
    void validate(Path installation) {
        Path launchDirectory = installation.toAbsolutePath().normalize();
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        try {
            if (!Files.isSameFile(workingDirectory, launchDirectory)) {
                throw workingDirectoryMismatch(launchDirectory, workingDirectory);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot verify the game working directory: " + launchDirectory, e);
        }

        if (!verifyProcWorkingDirectory(launchDirectory, workingDirectory)) {
            validateRelativeWorkingDirectory(launchDirectory, workingDirectory);
        }
    }

    private static boolean verifyProcWorkingDirectory(Path launchDirectory, Path workingDirectory) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")) {
            return false;
        }
        Path processDirectory = Path.of(File.separator, "proc", "self", "cwd");
        try {
            if (Files.isDirectory(processDirectory)) {
                if (!Files.isSameFile(processDirectory, launchDirectory)) {
                    throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                }
                return true;
            }
        } catch (IOException | SecurityException e) {
            LOGGER.debug("Cannot inspect process working directory through [{}]; using relative IO",
                    processDirectory, e);
        }
        return false;
    }

    /**
     * Checks relative file access when the process directory is unavailable through procfs.
     * A read-only installation can pass with a warning when a temporary probe cannot be created.
     *
     * @param launchDirectory installation to compare with relative file reads
     * @param workingDirectory NIO default directory reported in mismatch diagnostics
     * @throws IllegalStateException if the root cannot be resolved or relative reads contradict it
     */
    void validateRelativeWorkingDirectory(Path launchDirectory, Path workingDirectory) {
        Path resolvedRoot;
        Object directoryKey;
        try {
            resolvedRoot = launchDirectory.toRealPath();
            directoryKey = Files.readAttributes(resolvedRoot, BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot verify the game working directory: " + launchDirectory, e);
        }
        if (resolvedRoot.equals(verifiedRoot) && Objects.equals(directoryKey, verifiedDirectoryKey)) {
            return;
        }

        int checkedFiles = verifyRelativeFiles(resolvedRoot, workingDirectory);
        verifyOptionalWorkingDirectoryProbe(resolvedRoot, workingDirectory, checkedFiles);
        verifiedRoot = resolvedRoot;
        verifiedDirectoryKey = directoryKey;
    }

    private static int verifyRelativeFiles(Path launchDirectory, Path workingDirectory) {
        int checkedFiles = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(launchDirectory)) {
            for (Path entry : entries) {
                if (checkedFiles == 4) {
                    break;
                }
                if (!Files.isRegularFile(entry) || !Files.isReadable(entry)) {
                    continue;
                }
                try (FileInputStream absolute = new FileInputStream(entry.toFile())) {
                    byte[] expected = absolute.readNBytes(4096);
                    long expectedSize = absolute.getChannel().size();
                    // This checks the supported JVM's relative IO behavior, not a portable OS-cwd API.
                    try (FileInputStream relative = new FileInputStream(entry.getFileName().toString())) {
                        if (relative.getChannel().size() != expectedSize
                                || !Arrays.equals(expected, relative.readNBytes(4096))) {
                            throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("Relative Java IO cannot read installation file ["
                                + entry + "]. Change directory to the game root before starting Java.", e);
                    }
                    checkedFiles++;
                } catch (IOException | SecurityException e) {
                    LOGGER.debug("Cannot inspect working-directory reference file [{}]", entry, e);
                }
            }
        } catch (IOException | SecurityException e) {
            LOGGER.debug("Cannot enumerate working-directory reference files in [{}]", launchDirectory, e);
        }
        return checkedFiles;
    }

    private static void verifyOptionalWorkingDirectoryProbe(
            Path launchDirectory, Path workingDirectory, int checkedFiles) {
        Path probe = null;
        try {
            byte[] expected = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
            try {
                probe = Files.createTempFile(launchDirectory, ".avrix-cwd-", ".tmp");
                Files.write(probe, expected);
            } catch (IOException | SecurityException e) {
                LOGGER.warn("Cannot create optional working-directory probe in [{}]. Continuing after {} relative IO "
                                + "file check(s); matching samples do not prove directory identity. Verify the actual "
                                + "process working directory; -Duser.dir does not change it.",
                        launchDirectory, checkedFiles, e);
                return;
            }
            try (FileInputStream input = new FileInputStream(probe.getFileName().toString())) {
                if (!Arrays.equals(expected, input.readNBytes(expected.length + 1))) {
                    throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Relative Java IO cannot read the working-directory probe for ["
                    + launchDirectory + "]. Change directory to the game root before starting Java. "
                    + "Setting user.dir is not sufficient.", e);
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException | SecurityException e) {
                    LOGGER.warn("Failed to remove working-directory verification file [{}]", probe, e);
                }
            }
        }
    }

    private static IllegalStateException workingDirectoryMismatch(Path launchDirectory, Path workingDirectory) {
        return new IllegalStateException("Project Zomboid requires the JVM working directory to be ["
                + launchDirectory + "]; the NIO default directory is [" + workingDirectory
                + "]. Change directory to the game root before starting Java, or set the IDE working directory. "
                + "Setting user.dir or avrix.game.dir does not change the process working directory.");
    }
}
