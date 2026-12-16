package com.avrix.plugins;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Caches plugin archive entry names and small resource payloads.
 *
 * <p>The cache is keyed by normalized archive path and invalidated when the archive size or modification time
 * changes or when {@link #invalidate(Path)} is called. Archive indexes and payloads are bounded LRU caches;
 * large resources are read directly and are not retained.
 */
public final class PluginResourceCache {

    private static final long MAX_CACHED_RESOURCE_BYTES = 512L * 1024L;
    private static final int MAX_CACHED_RESOURCES = 128;
    private static final int MAX_CACHED_ARCHIVES = 128;
    private static final Map<Path, ArchiveIndex> INDEX_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        /**
         * Keeps the archive index within its established archive-count bound.
         *
         * @param eldest least recently used archive index considered for eviction
         * @return {@code true} when retaining the index would exceed the archive limit
         */
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, ArchiveIndex> eldest) {
            return size() > MAX_CACHED_ARCHIVES;
        }
    };
    // Guarded by RESOURCE_CACHE's monitor so version checks and cache updates are atomic without covering I/O.
    private static long invalidationVersion;
    private static final Map<ResourceKey, byte[]> RESOURCE_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                /**
                 * Keeps the payload cache within its established resource-count bound.
                 *
                 * @param eldest least recently used payload considered for eviction
                 * @return {@code true} when retaining the payload would exceed the resource limit
                 */
                @Override
                protected boolean removeEldestEntry(Map.Entry<ResourceKey, byte[]> eldest) {
                    return size() > MAX_CACHED_RESOURCES;
                }
            }
    );

    /**
     * Prevents instantiation of this utility class.
     *
     * @throws UnsupportedOperationException always
     */
    private PluginResourceCache() {
        throw new UnsupportedOperationException("PluginResourceCache utility class cannot be instantiated");
    }

    /**
     * Checks whether a JAR contains a regular file entry.
     *
     * @param jarPath     archive path
     * @param entryName   entry name
     * @return {@code true} when the entry exists and is not a directory
     * @throws IOException if the archive cannot be read
     */
    public static boolean containsEntry(Path jarPath, String entryName) throws IOException {
        return index(jarPath).membership().contains(entryName);
    }

    /**
     * Returns all non-directory entry names in JAR order.
     *
     * @param jarPath archive path
     * @return immutable list of entry names
     * @throws IOException if the archive cannot be read
     */
    public static List<String> entryNames(Path jarPath) throws IOException {
        return index(jarPath).entries();
    }

    /**
     * Drops cached archive index and payloads for one archive.
     *
     * <p>Subsequent reads reload the archive even when its size and modification time did not change.
     * In-flight reads started before invalidation cannot publish their results into the cache.
     *
     * @param jarPath archive path to invalidate
     */
    static void invalidate(Path jarPath) {
        Path archiveKey = normalize(jarPath);
        synchronized (RESOURCE_CACHE) {
            invalidationVersion++;
            INDEX_CACHE.remove(archiveKey);
            RESOURCE_CACHE.keySet().removeIf(key -> key.jarPath().equals(archiveKey));
        }
    }

    /**
     * Reads a resource, using the bounded payload cache for small files.
     *
     * @param jarPath   archive path
     * @param entryName entry name
     * @return resource bytes, or empty when the entry is absent
     * @throws IOException if the archive cannot be read
     */
    public static Optional<byte[]> read(Path jarPath, String entryName) throws IOException {
        final long size;
        final FileTime modified;
        try {
            BasicFileAttributes attributes = Files.readAttributes(jarPath, BasicFileAttributes.class);
            size = attributes.size();
            modified = attributes.lastModifiedTime();
        } catch (FileNotFoundException | NoSuchFileException e) {
            return Optional.empty();
        }

        Path archiveKey = normalize(jarPath);
        long version;
        ResourceKey cacheKey;
        byte[] cached;
        synchronized (RESOURCE_CACHE) {
            version = invalidationVersion;
            cacheKey = new ResourceKey(archiveKey, entryName, modified, size);
            cached = RESOURCE_CACHE.get(cacheKey);
        }
        if (cached != null) {
            return Optional.of(cached.clone());
        }

        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            JarEntry entry = jar.getJarEntry(entryName);
            if (entry == null || entry.isDirectory()) {
                return Optional.empty();
            }

            try (InputStream input = jar.getInputStream(entry)) {
                byte[] bytes = input.readAllBytes();
                if (bytes.length <= MAX_CACHED_RESOURCE_BYTES) {
                    byte[] copy = bytes.clone();
                    synchronized (RESOURCE_CACHE) {
                        if (invalidationVersion == version) {
                            RESOURCE_CACHE.put(cacheKey, copy);
                        }
                    }
                }
                return Optional.of(bytes);
            }
        } catch (FileNotFoundException e) {
            return Optional.empty();
        }
    }

    private static ArchiveIndex index(Path jarPath) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(jarPath, BasicFileAttributes.class);
        long size = attributes.size();
        FileTime modified = attributes.lastModifiedTime();
        Path archiveKey = normalize(jarPath);
        long version;
        synchronized (RESOURCE_CACHE) {
            version = invalidationVersion;
            ArchiveIndex cached = INDEX_CACHE.get(archiveKey);
            if (cached != null && cached.size() == size && cached.modified().equals(modified)) {
                return cached;
            }
        }

        List<String> entries = new ArrayList<>();
        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            var enumeration = jar.entries();
            while (enumeration.hasMoreElements()) {
                JarEntry entry = enumeration.nextElement();
                if (!entry.isDirectory()) {
                    entries.add(entry.getName());
                }
            }
        }

        ArchiveIndex index = new ArchiveIndex(size, modified, List.copyOf(entries), Set.copyOf(entries));
        synchronized (RESOURCE_CACHE) {
            if (invalidationVersion == version) {
                INDEX_CACHE.put(archiveKey, index);
            }
        }
        return index;
    }

    /**
     * Returns the normalized cache key for an archive path.
     *
     * @param jarPath archive path in any equivalent form
     * @return absolute normalized path used as a cache key
     */
    private static Path normalize(Path jarPath) {
        return jarPath.toAbsolutePath().normalize();
    }

    /**
     * Preserves enumeration order while providing constant-time expected membership checks.
     *
     * @param size archive size used for per-access invalidation
     * @param modified archive timestamp used for per-access invalidation
     * @param entries non-directory entry names in their original JAR order
     * @param membership immutable lookup set containing the same entry names
     */
    private record ArchiveIndex(long size, FileTime modified, List<String> entries, Set<String> membership) {
    }

    private record ResourceKey(Path jarPath, String entryName, FileTime modified, long size) {
    }
}
