package com.avrix.provider;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies best-effort native discovery reports its original enumeration error. */
@Isolated("Temporarily changes the native locator logger")
class NativeLibraryLocatorDiagnosticsTest {
    @TempDir
    private Path directory;

    @Test
    void shouldReportEnumerationFailureWhileKeepingAlreadyDiscoveredPaths() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "Deterministic denial requires POSIX directory permissions");
        Path natives = Files.createDirectories(directory.resolve("natives"));
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(natives);
        Logger logger = (Logger) LoggerFactory.getLogger(NativeLibraryLocator.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        try {
            Files.setPosixFilePermissions(natives, Set.of());
            assumeFalse(Files.isReadable(natives), "Privileged users can bypass the fixture's permissions");
            logger.setLevel(Level.WARN);
            logger.addAppender(events);
            assertThat(new NativeLibraryLocator("Linux", "amd64").locate(directory, true))
                    .containsExactly(directory.toAbsolutePath().normalize(), natives.toAbsolutePath().normalize());
            assertThat(events.list).hasSize(1);
            assertThat(events.list.getFirst().getFormattedMessage()).contains(natives.toString());
            assertThat(events.list.getFirst().getThrowableProxy()).isNotNull();
        } finally {
            try {
                Files.setPosixFilePermissions(natives, permissions);
            } finally {
                logger.detachAppender(events);
                logger.setLevel(previousLevel);
                events.stop();
            }
        }
    }
}
