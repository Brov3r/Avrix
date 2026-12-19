package com.avrix.provider.zomboid;

import org.slf4j.Logger;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Stores hash-bound approval decisions and merges unsaved changes with the latest on-disk snapshot.
 * <p>
 * Instance state is owned by one approval gate and accessed under that gate's monitor. The shared write lock
 * serializes saves from independent gates before they acquire the operating-system file lock.
 */
final class ZomboidApprovalStore {
    private static final String VERSION_LINE = "VERSION\t3";
    private static final String APPROVALS_FILE_NAME = "plugin-approvals.txt";
    private static final long WRITE_LOCK_TIMEOUT_MILLIS = 5_000L;
    private static final long FILE_LOCK_INITIAL_BACKOFF_MILLIS = 10L;
    private static final long FILE_LOCK_MAX_BACKOFF_MILLIS = 100L;
    private static final ReentrantLock STORE_WRITE_LOCK = new ReentrantLock();

    private final Path approvalsFile;
    private final Logger logger;
    private final Map<String, StoredDecision> approvals = new HashMap<>();
    private final Map<String, StoredDecision> unsavedDecisions = new HashMap<>();
    private boolean loaded;
    private boolean storageAvailable = true;

    ZomboidApprovalStore(Path configRoot, Logger logger) {
        this.approvalsFile = configRoot.resolve(APPROVALS_FILE_NAME);
        // Keep category-based logging configuration unchanged after extracting the store.
        this.logger = logger;
    }

    StoredDecision get(String sha256) {
        ensureLoaded();
        return approvals.get(sha256);
    }

    void remember(StoredDecision decision) {
        ensureLoaded();
        approvals.put(decision.sha256(), decision);
        unsavedDecisions.put(decision.sha256(), decision);
    }

    void flush() {
        if (!unsavedDecisions.isEmpty()) {
            saveApprovals();
        }
    }

    String previousHash(String modId, String pluginId, String currentHash) {
        ensureLoaded();
        // Matching only by mod ID would attribute another plugin's approval to a new archive in the same mod.
        if (pluginId.isBlank()) {
            return "";
        }
        return approvals.values().stream()
                .filter(StoredDecision::allow)
                .filter(decision -> decision.modId().equals(modId))
                .filter(decision -> decision.pluginId().equals(pluginId))
                .filter(decision -> !decision.sha256().equals(currentHash))
                .max(Comparator.comparingLong(StoredDecision::time))
                .map(StoredDecision::sha256)
                .orElse("");
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        loadApprovals();
    }

    private boolean prepareStorage() {
        try {
            Files.createDirectories(approvalsFile.getParent());
            storageAvailable = true;
            return true;
        } catch (IOException e) {
            if (storageAvailable) {
                logger.warn("Failed to create plugin approval directory [{}]; will retry on next flush",
                        approvalsFile.getParent(), e);
                storageAvailable = false;
            }
            return false;
        }
    }

    private void loadApprovals() {
        try {
            approvals.putAll(readApprovals());
            logger.info("Loaded {} plugin approval decision(s) from [{}]", approvals.size(), approvalsFile);
        } catch (IOException e) {
            logger.warn("Failed to read plugin approvals [{}]; starting with an empty store", approvalsFile, e);
            approvals.clear();
        }
    }

    private Map<String, StoredDecision> readApprovals() throws IOException {
        Map<String, StoredDecision> result = new HashMap<>();
        if (!Files.notExists(approvalsFile)) {
            for (String line : Files.readAllLines(approvalsFile, StandardCharsets.UTF_8)) {
                parseLine(line.split("\t", -1), result);
            }
        }
        return result;
    }

    private static void parseLine(String[] parts, Map<String, StoredDecision> target) {
        if (parts.length < 8 || !"APPROVAL".equals(parts[0])) {
            return;
        }

        String sha256 = parts[1];
        Boolean allow = parseBoolean(parts[2]);
        long time = parseLong(parts[3]);
        String modId = decode(parts[4]);
        String sourceType = decode(parts[5]);
        String sourceName = decode(parts[6]);
        String workshopId = decode(parts[7]);
        // Version 2 entries have no plugin identity and cannot be used as a previous version of a specific archive.
        String pluginId = parts.length > 8 ? decode(parts[8]) : "";
        if (sha256.isBlank() || allow == null) {
            return;
        }

        target.put(sha256, new StoredDecision(
                sha256,
                allow,
                time,
                modId,
                sourceType,
                sourceName,
                workshopId,
                pluginId
        ));
    }

    private boolean saveApprovals() {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WRITE_LOCK_TIMEOUT_MILLIS);
        // File locks overlap rather than wait inside one JVM, so serialize local writers before locking on disk.
        if (!acquireLocalWriteLock(deadlineNanos)) {
            logger.warn(
                    "Timed out waiting to save plugin approval store [{}]; decisions remain session-only",
                    approvalsFile
            );
            return false;
        }
        try {
            if (!prepareStorage()) {
                return false;
            }
            Path lockFile = approvalsFile.resolveSibling("plugin-approvals.lock");
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock lock = acquireFileLock(channel, deadlineNanos)) {
                if (lock == null) {
                    logger.warn(
                            "Timed out waiting for plugin approval store lock [{}]; decisions remain session-only",
                            approvalsFile
                    );
                    return false;
                }
                Map<String, StoredDecision> merged = readApprovals();
                merged.putAll(unsavedDecisions);
                StringBuilder content = new StringBuilder(VERSION_LINE).append('\n');
                merged.values().stream()
                        .sorted(Comparator.comparing(StoredDecision::sha256))
                        .forEach(decision -> content.append("APPROVAL")
                                .append('\t').append(decision.sha256())
                                .append('\t').append(decision.allow())
                                .append('\t').append(decision.time())
                                .append('\t').append(encode(decision.modId()))
                                .append('\t').append(encode(decision.sourceType()))
                                .append('\t').append(encode(decision.sourceName()))
                                .append('\t').append(encode(decision.workshopId()))
                                .append('\t').append(encode(decision.pluginId()))
                                .append('\n'));
                writeAtomically(approvalsFile, content.toString());
                approvals.clear();
                approvals.putAll(merged);
                unsavedDecisions.clear();
                logger.info("Saved {} plugin approval decision(s) to [{}]", approvals.size(), approvalsFile);
                return true;
            } catch (IOException e) {
                logger.warn(
                        "Failed to save plugin approval store [{}]; decisions remain session-only",
                        approvalsFile,
                        e
                );
                return false;
            }
        } finally {
            STORE_WRITE_LOCK.unlock();
        }
    }

    private static boolean acquireLocalWriteLock(long deadlineNanos) {
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return STORE_WRITE_LOCK.tryLock();
            }
            return STORE_WRITE_LOCK.tryLock(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static FileLock acquireFileLock(FileChannel channel, long deadlineNanos) throws IOException {
        long backoffMillis = FILE_LOCK_INITIAL_BACKOFF_MILLIS;
        while (true) {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock != null) {
                return lock;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return null;
            }
            long backoffNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(backoffMillis), remainingNanos);
            try {
                TimeUnit.NANOSECONDS.sleep(backoffNanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            backoffMillis = Math.min(backoffMillis * 2L, FILE_LOCK_MAX_BACKOFF_MILLIS);
        }
    }

    private static Boolean parseBoolean(String value) {
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String encode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        try {
            return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static void writeAtomically(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName() + "-", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(
                        temporary,
                        file,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                );
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Persistent allow or deny decision bound to one archive hash.
     */
    record StoredDecision(
            String sha256,
            boolean allow,
            long time,
            String modId,
            String sourceType,
            String sourceName,
            String workshopId,
            String pluginId
    ) {
    }
}
