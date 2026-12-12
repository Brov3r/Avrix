package com.avrix.provider.zomboid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Publishes independent Avrix marker owners in the Project Zomboid Lua cache.
 * <p>
 * Each activation owns a unique marker. Windows removes that marker when its handle closes, including on process
 * termination; other platforms publish atomic timestamp heartbeats. An atomically replaced registry distinguishes
 * owners, but does not prove that any owner is the JVM running the reader.
 * A single owner may also publish the legacy marker for older consumers; it is never shared between owners.
 */
public final class ZomboidRuntimeMarker implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidRuntimeMarker.class);

    static final String REGISTRY_NAME = "avrix-sessions.index";
    static final String REGISTRY_HEADER = "AVRIX-RUNTIME-1";
    static final String OWNER_PREFIX = "avrix-session-";
    private static final String LEGACY_OWNER_NAME = "avrix-legacy.owner";
    private static final Object REGISTRY_MONITOR = new Object();
    private static final long HEARTBEAT_INTERVAL_SECONDS = 30L;
    private static final int MAX_OWNERS = 256;

    /**
     * Whether the platform keeps a file opened with {@link StandardOpenOption#DELETE_ON_CLOSE} visible.
     */
    private static final boolean DELETE_ON_CLOSE_VISIBLE = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .startsWith("win");

    private Path directory;
    private Path marker;
    private Path legacyMarker;
    private Path publishedMarker;
    private String ownerId;
    private FileChannel channel;
    private FileChannel legacyChannel;
    private ScheduledExecutorService heartbeat;

    /**
     * Creates an inactive runtime marker manager.
     */
    public ZomboidRuntimeMarker() {
    }

    /**
     * Creates an independent marker owner in the configured working directory.
     *
     * @return one legacy path if exclusively owned, otherwise one private path, or an empty list on failure
     */
    public synchronized List<Path> activate() {
        return activate(null);
    }

    /**
     * Creates an independent runtime marker owner in the supplied game cache directory.
     * <p>
     * The files are placed in the {@code Lua} subdirectory exposed to {@code getFileReader}.
     * Repeated activation of this manager returns its original path without changing ownership.
     * The legacy path is a compatibility signal for its owner only, not a cache-wide active-session indicator.
     *
     * @param cacheRoot resolved game cache directory, or {@code null} to use the current working directory
     * @return one legacy path if exclusively owned, otherwise one private path, or an empty list on failure
     */
    public synchronized List<Path> activate(Path cacheRoot) {
        if (marker != null) {
            return List.of(publishedMarker);
        }

        directory = cacheRoot == null
                ? Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                : cacheRoot.toAbsolutePath().normalize().resolve("Lua");
        ownerId = UUID.randomUUID().toString();
        marker = directory.resolve(OWNER_PREFIX + ownerId + ".marker");
        String activatingOwner = ownerId;
        Path activatingDirectory = directory;
        try {
            Files.createDirectories(directory);
            if (DELETE_ON_CLOSE_VISIBLE) {
                channel = openWindowsMarker(marker);
            } else {
                writeTimestamp(marker);
            }
            updateRegistry(true);
            publishedMarker = legacyMarker != null ? legacyMarker : marker;
            if (!DELETE_ON_CLOSE_VISIBLE) {
                startHeartbeat();
            }
            return List.of(publishedMarker);
        } catch (IOException | UnsupportedOperationException | OverlappingFileLockException e) {
            LOGGER.warn("Failed to publish Avrix marker owner [{}] in [{}]", activatingOwner, activatingDirectory, e);
            releaseFiles(false);
            return List.of();
        }
    }

    /**
     * Stops this owner's heartbeat and removes only its registration and markers.
     */
    public synchronized void deactivate() {
        stopHeartbeat();
        if (marker == null) {
            return;
        }
        String closingOwner = ownerId;
        try {
            updateRegistry(false);
        } catch (IOException | UnsupportedOperationException | OverlappingFileLockException e) {
            LOGGER.warn("Failed to unregister Avrix marker owner [{}]", closingOwner, e);
        } finally {
            releaseFiles(false);
        }
    }

    /**
     * Releases only this owner's registration and markers; repeated calls have no effect.
     */
    @Override
    public void close() {
        deactivate();
    }

    private void startHeartbeat() {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "avrix-runtime-marker-heartbeat");
            thread.setDaemon(true);
            return thread;
        });

        executor.scheduleAtFixedRate(
                this::refreshHeartbeat,
                HEARTBEAT_INTERVAL_SECONDS,
                HEARTBEAT_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );

        heartbeat = executor;
    }

    private void stopHeartbeat() {
        ScheduledExecutorService executor = heartbeat;
        heartbeat = null;

        if (executor != null) {
            executor.shutdownNow();
        }
    }

    synchronized void refreshHeartbeat() {
        if (marker == null || DELETE_ON_CLOSE_VISIBLE) {
            return;
        }
        try {
            writeTimestamp(marker);
            if (legacyMarker != null) {
                writeTimestamp(legacyMarker);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to refresh Avrix marker owner [{}]", ownerId, e);
        }
    }

    private void updateRegistry(boolean register) throws IOException {
        Path currentDirectory = directory;
        String currentOwner = ownerId;
        // File locks coordinate JVMs; the monitor also prevents overlapping locks within this class loader.
        synchronized (REGISTRY_MONITOR) {
            // This lock file must not be unlinked while another JVM may be waiting on its inode.
            try (FileChannel lockChannel = FileChannel.open(currentDirectory.resolve("avrix-sessions.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock lock = lockChannel.lock()) {
                try {
                    List<Owner> owners = readRegistry(currentDirectory);
                    List<Owner> retained = new ArrayList<>();
                    for (Owner owner : owners) {
                        if (owner.id().equals(currentOwner)) {
                            continue;
                        }
                        if (owner.isAlive(currentDirectory)) {
                            retained.add(owner);
                        } else {
                            deleteQuietly(currentDirectory.resolve(OWNER_PREFIX + owner.id() + ".marker"));
                            if (owner.legacy() && legacyOwnerMatches(currentDirectory, owner.id())) {
                                deleteQuietly(currentDirectory.resolve(ZomboidConstants.RUNTIME_MARKER_NAME));
                                deleteQuietly(currentDirectory.resolve(LEGACY_OWNER_NAME));
                            }
                        }
                    }
                    if (register) {
                        if (retained.size() >= MAX_OWNERS) {
                            throw new IOException("Too many Avrix marker owners in " + currentDirectory);
                        }
                        claimLegacyMarker();
                        ProcessHandle process = ProcessHandle.current();
                        long started = process.info().startInstant().map(instant -> instant.toEpochMilli()).orElse(0L);
                        retained.add(new Owner(currentOwner, process.pid(), started,
                                DELETE_ON_CLOSE_VISIBLE, legacyMarker != null));
                    } else {
                        releaseFiles(true);
                    }
                    StringBuilder snapshot = new StringBuilder(REGISTRY_HEADER).append('\n');
                    for (Owner owner : retained) {
                        snapshot.append(owner.encode()).append('\n');
                    }
                    snapshot.append("END\n");
                    publishAtomically(currentDirectory.resolve(REGISTRY_NAME), snapshot.toString());
                } catch (IOException | RuntimeException e) {
                    releaseFiles(true);
                    throw e;
                }
            }
        }
    }

    private static List<Owner> readRegistry(Path directory) throws IOException {
        Path registry = directory.resolve(REGISTRY_NAME);
        if (Files.notExists(registry)) {
            return List.of();
        }
        List<String> lines = Files.readAllLines(registry, StandardCharsets.US_ASCII);
        if (lines.size() < 2 || lines.size() > MAX_OWNERS + 2
                || !REGISTRY_HEADER.equals(lines.getFirst()) || !"END".equals(lines.getLast())) {
            throw new IOException("Invalid Avrix marker registry: " + registry);
        }
        List<Owner> owners = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (String line : lines.subList(1, lines.size() - 1)) {
            Owner owner = Owner.decode(line);
            if (!ids.add(owner.id())) {
                throw new IOException("Duplicate Avrix marker owner: " + owner.id());
            }
            owners.add(owner);
        }
        return owners;
    }

    private void claimLegacyMarker() throws IOException {
        Path target = directory.resolve(ZomboidConstants.RUNTIME_MARKER_NAME);
        if (!Files.notExists(target)) {
            return;
        }
        publishAtomically(directory.resolve(LEGACY_OWNER_NAME), ownerId);
        if (DELETE_ON_CLOSE_VISIBLE) {
            legacyChannel = openWindowsMarker(target);
        } else {
            writeTimestamp(target);
        }
        legacyMarker = target;
    }

    private static FileChannel openWindowsMarker(Path target) throws IOException {
        FileChannel opened = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                StandardOpenOption.DELETE_ON_CLOSE);
        try {
            writeTimestamp(opened);
            return opened;
        } catch (IOException | RuntimeException e) {
            closeQuietly(opened);
            throw e;
        }
    }

    static void writeTimestamp(Path target) throws IOException {
        publishAtomically(target, timestampValue());
    }

    private static void publishAtomically(Path target, String content) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), "avrix-publish-", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.US_ASCII);
            // A non-atomic fallback would reintroduce partial reads; retain the old snapshot if unsupported.
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void releaseFiles(boolean registryLocked) {
        closeQuietly(channel);
        if (!DELETE_ON_CLOSE_VISIBLE && marker != null) {
            deleteQuietly(marker);
        }
        releaseLegacyMarker(registryLocked);
        channel = null;
        marker = null;
        directory = null;
        ownerId = null;
        publishedMarker = null;
    }

    private void releaseLegacyMarker(boolean registryLocked) {
        closeQuietly(legacyChannel);
        if (directory != null && registryLocked && legacyOwnerMatches(directory, ownerId)) {
            if (!DELETE_ON_CLOSE_VISIBLE && legacyMarker != null) {
                deleteQuietly(legacyMarker);
            }
            deleteQuietly(directory.resolve(LEGACY_OWNER_NAME));
        } else if (!DELETE_ON_CLOSE_VISIBLE && legacyMarker != null) {
            LOGGER.warn("Leaving legacy marker [{}] unchanged without a verified registry lock and owner",
                    legacyMarker);
        }
        legacyChannel = null;
        legacyMarker = null;
    }

    private static boolean legacyOwnerMatches(Path directory, String id) {
        Path owner = directory.resolve(LEGACY_OWNER_NAME);
        if (id == null || Files.notExists(owner)) {
            return false;
        }
        try {
            return id.equals(Files.readString(owner, StandardCharsets.US_ASCII));
        } catch (IOException e) {
            LOGGER.warn("Cannot verify legacy marker ownership [{}]", owner, e);
            return false;
        }
    }

    private static void deleteQuietly(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            LOGGER.warn("Failed to remove Avrix marker [{}]", target, e);
        }
    }

    private static void writeTimestamp(FileChannel target) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(timestampValue().getBytes(StandardCharsets.US_ASCII));
        target.position(0);
        while (buffer.hasRemaining()) {
            target.write(buffer);
        }
        target.force(false);
    }

    private static String timestampValue() {
        return String.format(Locale.ROOT, "%020d", System.currentTimeMillis());
    }

    private static void closeQuietly(FileChannel target) {
        if (target == null) {
            return;
        }
        try {
            target.close();
        } catch (IOException e) {
            LOGGER.warn("Failed to close Avrix marker handle", e);
        }
    }

    private record Owner(String id, long pid, long started, boolean windows, boolean legacy) {
        private String encode() {
            return id + "|" + pid + "|" + started + "|" + (windows ? "W" : "H") + "|" + (legacy ? "L" : "N");
        }

        private static Owner decode(String line) throws IOException {
            String[] fields = line.split("\\|", -1);
            if (fields.length != 5 || !fields[0].matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    || !fields[1].matches("[1-9][0-9]*") || !fields[2].matches("[0-9]+")
                    || !fields[3].matches("[WH]") || !fields[4].matches("[LN]")) {
                throw new IOException("Invalid Avrix marker owner record");
            }
            try {
                return new Owner(fields[0], Long.parseLong(fields[1]), Long.parseLong(fields[2]),
                        "W".equals(fields[3]), "L".equals(fields[4]));
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Avrix marker process identity", e);
            }
        }

        private boolean isAlive(Path directory) {
            if (Files.notExists(directory.resolve(OWNER_PREFIX + id + ".marker"))) {
                return false;
            }
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).filter(process ->
                    started == 0L || process.info().startInstant()
                            .map(instant -> instant.toEpochMilli() == started).orElse(true)).isPresent();
        }
    }
}
