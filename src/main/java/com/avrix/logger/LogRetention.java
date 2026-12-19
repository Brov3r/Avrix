package com.avrix.logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Applies age and size retention to standard Avrix log files.
 * <p>
 * Only {@code avrix.log}, legacy {@code avrix.yyyy-MM-dd.N.log}, per-launch
 * {@code avrix-yyyy-MM-dd_HH-mm-ss-SSS.log}, and their matching rolling {@code .yyyy-MM-dd.N.log} files are
 * eligible. Logback rotates files inside one launch, but a unique active file name per launch means its rolling
 * policy cannot see files created by earlier launches. This utility enforces the same limits across launches and
 * deliberately avoids SLF4J so the bootstrap entrypoint can run it before the logger subsystem is initialized.
 */
public final class LogRetention {

    private static final String LOG_DIR_PROPERTY = "avrix.log.dir";
    private static final Path DEFAULT_LOG_DIR = Path.of("./logs");
    private static final Pattern LEGACY_LOG_FILE_PATTERN =
            Pattern.compile("avrix(?:\\.\\d{4}-\\d{2}-\\d{2}\\.\\d+)?\\.log");
    private static final Pattern LAUNCH_LOG_FILE_PATTERN = Pattern.compile(
            "avrix-\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}-\\d{3}(?:\\.\\d{4}-\\d{2}-\\d{2}\\.\\d+)?\\.log");
    private static final int DEFAULT_MAX_HISTORY_DAYS = 7;
    private static final long DEFAULT_TOTAL_SIZE_CAP_BYTES = 1L << 30;

    /**
     * Prevents instantiation of this utility class.
     *
     * @throws UnsupportedOperationException always
     */
    private LogRetention() {
        throw new UnsupportedOperationException("LogRetention utility class cannot be instantiated");
    }

    /**
     * Deletes expired standard Avrix log files and enforces the total size cap.
     * <p>
     * Missing or unreadable log directories are ignored, and individual deletion failures do not stop cleanup. The
     * newest file remaining after age-based cleanup is preserved by size-based cleanup, even when it alone exceeds
     * the size cap. Age-based cleanup may remove every expired file. Callers that need retention before logging
     * should invoke this method before creating the first SLF4J logger.
     */
    public static void cleanup() {
        try {
            cleanup(resolveLogDirectory(), DEFAULT_MAX_HISTORY_DAYS, DEFAULT_TOTAL_SIZE_CAP_BYTES);
        } catch (RuntimeException e) {
            // Retention is best-effort and must never block startup.
        }
    }

    /**
     * Applies retention to an explicit log directory.
     * Age-based cleanup may delete every expired file; size-based cleanup preserves the newest remaining file.
     *
     * @param logDirectory      directory to scan; null or a non-directory path skips cleanup
     * @param maxHistoryDays    maximum file age in days; non-positive disables age-based deletion
     * @param totalSizeCapBytes maximum combined size of all log files; non-positive disables size-based deletion
     */
    public static void cleanup(Path logDirectory, int maxHistoryDays, long totalSizeCapBytes) {
        if (logDirectory == null || !Files.isDirectory(logDirectory)) {
            return;
        }

        List<LogFile> logFiles = listLogFiles(logDirectory);
        if (logFiles.isEmpty()) {
            return;
        }

        if (maxHistoryDays > 0) {
            Instant cutoff = Instant.now().minus(maxHistoryDays, ChronoUnit.DAYS);
            logFiles.removeIf(file -> {
                return file.lastModified().isBefore(cutoff) && deleteQuietly(file.path());
            });
        }

        if (totalSizeCapBytes <= 0L) {
            return;
        }

        logFiles.sort(Comparator.comparing(LogFile::lastModified));
        long totalSize = logFiles.stream().mapToLong(LogFile::size).sum();
        for (int index = 0; index < logFiles.size() - 1 && totalSize > totalSizeCapBytes; index++) {
            LogFile file = logFiles.get(index);
            if (deleteQuietly(file.path())) {
                totalSize -= file.size();
            }
        }
    }

    private static List<LogFile> listLogFiles(Path logDirectory) {
        List<LogFile> files = new ArrayList<>();
        try (var paths = Files.list(logDirectory)) {
            paths.filter(Files::isRegularFile)
                    .filter(LogRetention::isLogFile)
                    .forEach(path -> addLogFile(path, files));
        } catch (IOException e) {
            return List.of();
        }
        return files;
    }

    private static void addLogFile(Path path, List<LogFile> target) {
        try {
            target.add(new LogFile(
                    path,
                    Files.size(path),
                    Files.getLastModifiedTime(path).toInstant()
            ));
        } catch (IOException e) {
            // Ignore files that disappear or become unreadable while the directory is being scanned.
        }
    }

    private static boolean isLogFile(Path path) {
        String name = path.getFileName().toString();
        return LEGACY_LOG_FILE_PATTERN.matcher(name).matches()
                || LAUNCH_LOG_FILE_PATTERN.matcher(name).matches();
    }

    private static boolean deleteQuietly(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            return false;
        }
    }

    private static Path resolveLogDirectory() {
        String configured = System.getProperty(LOG_DIR_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return DEFAULT_LOG_DIR;
        }

        try {
            return Path.of(configured);
        } catch (InvalidPathException e) {
            return DEFAULT_LOG_DIR;
        }
    }

    private record LogFile(Path path, long size, Instant lastModified) {
    }
}
