package com.avrix.logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for cross-launch log retention.
 */
class LogRetentionTest {

    @TempDir
    private Path logDirectory;

    @Test
    void shouldDeleteExpiredLogFilesAndKeepRecentOnes() throws Exception {
        Path expired = writeLog("avrix-2025-01-01_00-00-00-001.log", 16, Instant.now().minus(10, ChronoUnit.DAYS));
        Path legacyExpired = writeLog("avrix.log", 16, Instant.now().minus(10, ChronoUnit.DAYS));
        Path recent = writeLog("avrix-2025-01-01_00-00-00-002.log", 16, Instant.now().minus(1, ChronoUnit.DAYS));
        Path unrelated = writeLog("other.log", 16, Instant.now().minus(10, ChronoUnit.DAYS));

        LogRetention.cleanup(logDirectory, 7, 1_000L);

        assertThat(expired).doesNotExist();
        assertThat(legacyExpired).doesNotExist();
        assertThat(recent).exists();
        assertThat(unrelated).exists();
    }

    @Test
    void shouldRetainOnlyStandardLogNamesAndPreserveApiBackupAndNonStandardFiles() throws Exception {
        Instant expired = Instant.now().minus(10, ChronoUnit.DAYS);
        Path legacyRolling = writeLog("avrix.2025-01-01.0.log", 16, expired);
        Path launchRolling = writeLog(
                "avrix-2025-01-01_00-00-00-000.2025-01-02.0.log", 16, expired);
        Path apiLog = writeLog("avrix-api.log", 16, expired);
        Path backupLog = writeLog("avrix.backup.log", 16, expired);
        Path nonStandard = writeLog("avrix-expired.log", 16, expired);
        Path missingIndex = writeLog("avrix.2025-01-01.log", 16, expired);

        LogRetention.cleanup(logDirectory, 7, 1_000L);

        assertThat(legacyRolling).doesNotExist();
        assertThat(launchRolling).doesNotExist();
        assertThat(apiLog).exists();
        assertThat(backupLog).exists();
        assertThat(nonStandard).exists();
        assertThat(missingIndex).exists();
    }

    @Test
    void shouldDeleteOldestFilesUntilTotalSizeCapIsMet() throws Exception {
        Path oldest = writeLog("avrix-2025-01-01_00-00-00-001.log", 60, Instant.now().minus(3, ChronoUnit.DAYS));
        Path middle = writeLog("avrix-2025-01-01_00-00-00-002.log", 60, Instant.now().minus(2, ChronoUnit.DAYS));
        Path newest = writeLog("avrix-2025-01-01_00-00-00-003.log", 60, Instant.now().minus(1, ChronoUnit.DAYS));

        LogRetention.cleanup(logDirectory, 7, 100L);

        assertThat(oldest).doesNotExist();
        assertThat(middle).doesNotExist();
        assertThat(newest).exists();
    }

    @Test
    void shouldKeepNewestFileWhenItAloneExceedsSizeCap() throws Exception {
        Path only = writeLog("avrix-2025-01-01_00-00-00-001.log", 200, Instant.now());

        LogRetention.cleanup(logDirectory, 7, 100L);

        assertThat(only).exists();
    }

    @Test
    void shouldIgnoreMissingLogDirectory() {
        Path missing = logDirectory.resolve("missing");

        LogRetention.cleanup(missing, 7, 100L);

        assertThat(missing).doesNotExist();
    }

    private Path writeLog(String name, int size, Instant modified) throws IOException {
        Path file = logDirectory.resolve(name);
        Files.writeString(file, "x".repeat(size));
        Files.setLastModifiedTime(file, FileTime.from(modified));
        return file;
    }
}
