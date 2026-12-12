package com.avrix.plugins;

import com.avrix.core.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLConnection;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Immutable runtime descriptor and isolated resource provider for an Avrix plugin or game provider.
 * <p>
 * In unified ClassLoader runtimes (e.g., KnotClassLoader), classpath resource lookups are vulnerable
 * to cross-JAR collisions. This record guarantees isolated, deterministic resource resolution directly
 * from the underlying physical JAR archive.
 *
 * @param pluginPath physical path to the plugin JAR file on disk; {@code null} for virtual/synthetic plugins
 * @param iconURI    URI pointing to the plugin icon graphic; {@code null} if omitted
 * @param instance   first initialized {@link Plugin} handler; {@code null} for library/mixin-only plugins
 * @param instances  initialized {@link Plugin} handlers in startup order; empty for library/mixin-only plugins
 * @param metadata   declarative manifest descriptor; cannot be {@code null}
 * @param dataDirectory writable directory owned by this plugin for persistent runtime files; {@code null} when the
 *                      runtime layout is not applicable (synthetic or core descriptors)
 */
public record PluginData(
        Path pluginPath,
        URI iconURI,
        Plugin instance,
        List<Plugin> instances,
        Metadata metadata,
        Path dataDirectory
) {
    private static final Logger LOGGER = LoggerFactory.getLogger(PluginData.class);

    /**
     * Compact constructor enforcing domain invariants, path normalization, and immutable handler storage.
     * <p>
     * The legacy {@code instance} component always mirrors the first entry of {@code instances}, so both single- and
     * multi-handler descriptors expose a single unambiguous value through {@link #instance()}.
     *
     * @param pluginPath plugin archive path, or {@code null} for a synthetic component
     * @param iconURI optional plugin icon URI
     * @param instance fallback handler when {@code instances} is null or empty
     * @param instances handlers to copy; null or empty uses the fallback handler when present
     * @param metadata non-null plugin or runtime component metadata
     * @param dataDirectory optional plugin-owned data directory to normalize without creating it
     * @throws NullPointerException if {@code metadata} is {@code null} or {@code instances} contains {@code null}
     */
    public PluginData {
        Objects.requireNonNull(metadata, "Plugin metadata cannot be null");
        pluginPath = (pluginPath != null) ? pluginPath.toAbsolutePath().normalize() : null;
        dataDirectory = (dataDirectory != null) ? dataDirectory.toAbsolutePath().normalize() : null;
        if (instances == null || instances.isEmpty()) {
            instances = instance != null ? List.of(instance) : List.of();
        } else {
            instances = List.copyOf(instances);
        }
        instance = instances.isEmpty() ? null : instances.getFirst();
    }

    /**
     * Secondary constructor for descriptors without a plugin data directory.
     *
     * @param pluginPath physical JAR path on disk; can be {@code null}
     * @param iconURI    URI pointing to the plugin icon; can be {@code null}
     * @param instance   first plugin handler; can be {@code null}
     * @param instances  plugin handlers in startup order; can be {@code null}
     * @param metadata   plugin metadata descriptor; cannot be {@code null}
     * @throws NullPointerException if {@code metadata} is null or {@code instances} contains a null handler
     */
    public PluginData(Path pluginPath, URI iconURI, Plugin instance, List<Plugin> instances, Metadata metadata) {
        this(pluginPath, iconURI, instance, instances, metadata, null);
    }

    /**
     * Secondary constructor supporting legacy {@link File} references and a single handler.
     *
     * @param pluginFile physical JAR file on disk; can be {@code null}
     * @param iconURI    URI pointing to the plugin icon; can be {@code null}
     * @param instance   plugin handler; can be {@code null}
     * @param metadata   plugin metadata descriptor; cannot be {@code null}
     * @throws NullPointerException if {@code metadata} is null
     */
    public PluginData(File pluginFile, URI iconURI, Plugin instance, Metadata metadata) {
        this(pluginFile != null ? pluginFile.toPath() : null, iconURI, instance, null, metadata);
    }

    /**
     * Secondary constructor supporting a path reference and a single handler.
     *
     * @param pluginPath physical JAR path on disk; can be {@code null}
     * @param iconURI    URI pointing to the plugin icon; can be {@code null}
     * @param instance   plugin handler; can be {@code null}
     * @param metadata   plugin metadata descriptor; cannot be {@code null}
     * @throws NullPointerException if {@code metadata} is null
     */
    public PluginData(Path pluginPath, URI iconURI, Plugin instance, Metadata metadata) {
        this(pluginPath, iconURI, instance, null, metadata);
    }

    /**
     * Secondary constructor for synthetic or core game providers containing only metadata.
     *
     * @param metadata plugin metadata descriptor; cannot be {@code null}
     * @throws NullPointerException if {@code metadata} is null
     */
    public PluginData(Metadata metadata) {
        this((Path) null, null, null, null, metadata);
    }

    /**
     * Returns the unique string identifier of the plugin.
     *
     * @return non-null plugin ID
     */
    public String id() {
        return metadata.id();
    }

    /**
     * Retrieves the physical {@link Path} to the plugin JAR archive.
     *
     * @return optional containing the absolute path, or empty if synthetic
     */
    public Optional<Path> getPluginPath() {
        return Optional.ofNullable(pluginPath);
    }

    /**
     * Retrieves the physical {@link File} of the plugin JAR archive.
     *
     * @return optional containing the file handle, or empty if synthetic
     */
    public Optional<File> getPluginFile() {
        return Optional.ofNullable(pluginPath).map(Path::toFile);
    }

    /**
     * Retrieves the URI pointing to the plugin icon asset.
     *
     * @return optional containing the icon URI, or empty if not provided
     */
    public Optional<URI> getPluginIconURI() {
        return Optional.ofNullable(iconURI);
    }

    /**
     * Returns the writable directory owned by this plugin, creating it on first access.
     * <p>
     * The directory is created lazily so attaching an archive or merely describing a core component never touches the
     * filesystem. Every handler of the same plugin shares one descriptor and therefore one directory.
     * Managed directory links and junctions are rejected to prevent sharing another plugin's storage. Callers must not
     * replace directories concurrently; the returned path is not a filesystem sandbox.
     *
     * @return optional containing the absolute normalized directory path, or empty for synthetic and core descriptors
     * @throws UncheckedIOException if the directory cannot be created or a managed directory redirects through a link
     */
    public Optional<Path> getDataDirectory() {
        if (dataDirectory == null || isSynthetic()) {
            return Optional.empty();
        }

        try {
            PluginDataDirectories.create(dataDirectory);
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "Failed to create data directory [%s] for plugin [%s]".formatted(dataDirectory, id()),
                    e
            );
        }
        return Optional.of(dataDirectory);
    }

    /**
     * Retrieves the first successfully initialized {@link Plugin} lifecycle instance.
     * <p>
     * For plugins with several active entrypoints this is the first handler in startup order, which preserves the
     * legacy single-instance contract. Use {@link #instances()} to access every initialized handler.
     *
     * @return optional containing the first initialized handler, or empty if library-only
     */
    public Optional<Plugin> getPluginInstance() {
        return Optional.ofNullable(instance);
    }

    /**
     * Checks if this descriptor represents a virtual or synthetic provider without an on-disk JAR.
     *
     * @return {@code true} if synthetic; {@code false} if backed by a physical archive
     */
    public boolean isSynthetic() {
        return pluginPath == null || !Files.isRegularFile(pluginPath);
    }

    /**
     * Checks if a resource exists at the given relative path within the plugin's JAR archive.
     *
     * @param resourcePath relative path to the resource inside the JAR (e.g., {@code "assets/config.json"})
     * @return {@code true} if the resource exists and is a file entry; {@code false} otherwise
     */
    public boolean hasResource(String resourcePath) {
        if (isSynthetic() || resourcePath == null || resourcePath.isBlank()) {
            return false;
        }

        String normalizedPath = normalizeResourcePath(resourcePath);
        if (normalizedPath.isEmpty()) {
            return false;
        }

        try {
            return PluginResourceCache.containsEntry(pluginPath, normalizedPath);
        } catch (IOException e) {
            LOGGER.warn("Failed to inspect resource [{}] in plugin [{}]: {}", normalizedPath, id(), e.getMessage());
            return false;
        }
    }

    /**
     * Opens an in-memory {@link InputStream} for a resource located inside the plugin's JAR archive.
     *
     * @param resourcePath relative path to the resource inside the JAR (e.g., {@code "assets/lang/en_US.json"})
     * @return optional containing an in-memory stream, or empty if not found or synthetic
     * @throws IOException if an unrecoverable I/O error occurs while reading the archive
     */
    public Optional<InputStream> openResource(String resourcePath) throws IOException {
        return readResourceBytes(resourcePath).map(ByteArrayInputStream::new);
    }

    /**
     * Reads all raw bytes of a resource located inside the plugin's JAR archive.
     *
     * @param resourcePath relative path to the resource inside the JAR
     * @return optional containing the raw byte array, or empty if not found
     * @throws IOException if reading the archive fails
     */
    public Optional<byte[]> readResourceBytes(String resourcePath) throws IOException {
        if (isSynthetic() || resourcePath == null || resourcePath.isBlank()) {
            return Optional.empty();
        }

        String normalizedPath = normalizeResourcePath(resourcePath);
        if (normalizedPath.isEmpty()) {
            return Optional.empty();
        }

        return PluginResourceCache.read(pluginPath, normalizedPath);
    }

    /**
     * Reads the full text content of a resource using UTF-8 character encoding.
     *
     * @param resourcePath relative path to the resource inside the JAR
     * @return optional containing decoded text, or empty if not found
     * @throws IOException if reading the archive fails
     */
    public Optional<String> readResourceString(String resourcePath) throws IOException {
        return readResourceString(resourcePath, StandardCharsets.UTF_8);
    }

    /**
     * Reads the full text content of a resource using a specified character encoding.
     *
     * @param resourcePath relative path to the resource inside the JAR
     * @param charset      character encoding to decode bytes
     * @return optional containing decoded text, or empty if not found
     * @throws IOException          if reading the archive fails
     * @throws NullPointerException if {@code charset} is {@code null}
     */
    public Optional<String> readResourceString(String resourcePath, Charset charset) throws IOException {
        Objects.requireNonNull(charset, "Charset cannot be null");
        return readResourceBytes(resourcePath).map(bytes -> new String(bytes, charset));
    }

    /**
     * Opens an {@link InputStream} to the plugin's icon graphic from its resolved URI or JAR entry.
     * <p>
     * Streams opened from {@code jar:} URIs bypass the JVM URL cache, so the archive is released when the
     * returned stream is closed instead of remaining cached for the lifetime of the process.
     *
     * @return optional containing an input stream for the icon, or empty if no icon is configured
     * @throws IOException if an I/O error occurs opening the stream
     */
    public Optional<InputStream> openIconStream() throws IOException {
        if (iconURI == null) {
            return Optional.empty();
        }
        String scheme = iconURI.getScheme();
        if ("jar".equalsIgnoreCase(scheme)) {
            URLConnection connection = iconURI.toURL().openConnection();
            connection.setUseCaches(false);
            return Optional.of(connection.getInputStream());
        }
        if ("file".equalsIgnoreCase(scheme)
                || "http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme)) {
            return Optional.of(iconURI.toURL().openStream());
        }
        return openResource(iconURI.getPath());
    }

    /**
     * Extracts a single resource from the plugin's JAR archive directly to a local filesystem target.
     *
     * @param resourcePath relative path to the resource inside the JAR
     * @param destination  target file path on the local filesystem
     * @param overwrite    whether to replace existing destination files
     * @return {@code true} if the resource was successfully extracted; {@code false} otherwise
     * @throws IOException          if an I/O error occurs during extraction
     * @throws NullPointerException if {@code destination} is {@code null}
     */
    public boolean extractResource(String resourcePath, Path destination, boolean overwrite) throws IOException {
        Objects.requireNonNull(destination, "Destination path cannot be null");
        if (isSynthetic() || resourcePath == null || resourcePath.isBlank()) {
            return false;
        }

        String normalizedPath = normalizeResourcePath(resourcePath);
        if (normalizedPath.isEmpty()) {
            return false;
        }

        try (JarFile jar = new JarFile(pluginPath.toFile(), false)) {
            JarEntry entry = jar.getJarEntry(normalizedPath);
            if (entry == null || entry.isDirectory()) {
                return false;
            }

            Path parent = destination.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            try (InputStream in = jar.getInputStream(entry)) {
                return copyResource(in, destination, overwrite);
            }
        }
    }

    /**
     * Extracts an entire directory of resources from the JAR archive to a local filesystem directory.
     * <p>
     * The caller-selected root is resolved to its real directory. Nested directory links are allowed only when
     * their resolved destinations remain inside that root. Callers must not concurrently replace destination
     * directories during extraction; this utility is not a filesystem sandbox.
     *
     * @param directoryPath relative path of the source directory inside the JAR (e.g., {@code "media/lua/"})
     * @param targetDir     target directory on the local filesystem
     * @param overwrite     whether to overwrite existing files
     * @return number of files successfully extracted
     * @throws IOException          if directory creation or file copying fails, or a directory link escapes the root
     * @throws NullPointerException if {@code targetDir} is {@code null}
     */
    public int extractDirectory(String directoryPath, Path targetDir, boolean overwrite) throws IOException {
        Objects.requireNonNull(targetDir, "Target directory cannot be null");
        if (isSynthetic() || directoryPath == null) {
            return 0;
        }

        String normalizedDir = normalizeResourcePath(directoryPath);
        if (!normalizedDir.isEmpty() && !normalizedDir.endsWith("/")) {
            normalizedDir += "/";
        }

        Path normalizedTarget = targetDir.toAbsolutePath().normalize();
        int extractedCount = 0;

        try (JarFile jar = new JarFile(pluginPath.toFile(), false)) {
            Path realTarget = null;
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();

                if (!name.startsWith(normalizedDir)) {
                    continue;
                }

                String relativePath = name.substring(normalizedDir.length());
                if (relativePath.isBlank()) {
                    continue;
                }

                Path destination = normalizedTarget.resolve(relativePath).normalize();
                if (!destination.startsWith(normalizedTarget)) {
                    LOGGER.warn("Zip Slip vulnerability detected for entry [{}] in plugin [{}]", name, id());
                    continue;
                }

                if (realTarget == null) {
                    Files.createDirectories(normalizedTarget);
                    realTarget = normalizedTarget.toRealPath();
                }
                Path relativeDestination = normalizedTarget.relativize(destination);

                if (entry.isDirectory()) {
                    extractionDirectory(realTarget, relativeDestination);
                    continue;
                }

                Path parent = extractionDirectory(realTarget, relativeDestination.getParent());
                destination = parent.resolve(relativeDestination.getFileName());

                try (InputStream in = jar.getInputStream(entry)) {
                    if (copyResource(in, destination, overwrite)) {
                        extractedCount++;
                    }
                }
            }
        }
        return extractedCount;
    }

    private static Path extractionDirectory(Path realRoot, Path relativeDirectory) throws IOException {
        Path current = realRoot;
        if (relativeDirectory == null) {
            return current;
        }
        for (Path part : relativeDirectory) {
            Path candidate = current.resolve(part);
            try {
                Files.createDirectory(candidate);
            } catch (FileAlreadyExistsException ignored) {
                // Resolve existing directories before descending so a junction cannot redirect directory creation.
            }
            current = candidate.toRealPath();
            if (!current.startsWith(realRoot) || !Files.isDirectory(current)) {
                throw new IOException(
                        "Extraction directory escapes the target root or is not a directory: " + candidate
                );
            }
        }
        return current;
    }

    private static boolean copyResource(InputStream input, Path destination, boolean overwrite) throws IOException {
        try {
            if (overwrite) {
                Files.copy(input, destination, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.copy(input, destination);
            }
            return true;
        } catch (FileAlreadyExistsException e) {
            if (overwrite) {
                throw e;
            }
            return false;
        }
    }

    /**
     * Resolves a standard {@code jar:} scheme URI pointing directly to the resource entry inside the archive.
     *
     * @param resourcePath relative path to the resource inside the JAR
     * @return optional containing the absolute JAR URI, or empty if synthetic or path is invalid
     */
    public Optional<URI> getResourceURI(String resourcePath) {
        if (isSynthetic() || resourcePath == null || resourcePath.isBlank()) {
            return Optional.empty();
        }

        String normalizedPath = normalizeResourcePath(resourcePath);
        if (normalizedPath.isEmpty()) {
            return Optional.empty();
        }

        try {
            return Optional.of(jarResourceURI(pluginPath, normalizedPath));
        } catch (URISyntaxException e) {
            LOGGER.warn(
                    "Failed to construct URI for resource [{}] in plugin [{}]: {}",
                    resourcePath,
                    id(),
                    e.getMessage()
            );
            return Optional.empty();
        }
    }

    /**
     * Builds a JAR URI with an unambiguous archive boundary and an encoded entry path.
     *
     * @param archive physical archive path
     * @param entryPath relative entry name inside the archive
     * @return URI usable by standard JAR URL connections
     * @throws URISyntaxException if the entry path cannot form a URI
     */
    static URI jarResourceURI(Path archive, String entryPath) throws URISyntaxException {
        String fileUri = archive.toUri().toASCIIString().replace("!", "%21");
        URI pathUri = new URI(null, null, "/" + entryPath, null);
        return URI.create("jar:" + fileUri + "!" + pathUri.toASCIIString());
    }

    /**
     * Lists all resource entry names located inside a given directory inside the plugin's JAR archive.
     *
     * @param directoryPath relative path to the directory inside the JAR (e.g., {@code "assets/mixins/"})
     * @param recursive     whether to traverse nested subdirectories
     * @return unmodifiable list of matching entry paths, or an empty list if not found or synthetic
     */
    public List<String> listResources(String directoryPath, boolean recursive) {
        if (isSynthetic() || directoryPath == null) {
            return List.of();
        }

        String normalizedDir = normalizeResourcePath(directoryPath);
        if (!normalizedDir.isEmpty() && !normalizedDir.endsWith("/")) {
            normalizedDir += "/";
        }

        List<String> results = new ArrayList<>();
        try {
            for (String name : PluginResourceCache.entryNames(pluginPath)) {
                if (!name.startsWith(normalizedDir)) {
                    continue;
                }

                if (!recursive) {
                    String relativePart = name.substring(normalizedDir.length());
                    if (relativePart.contains("/")) {
                        continue;
                    }
                }

                results.add(name);
            }
            return List.copyOf(results);
        } catch (IOException e) {
            LOGGER.warn(
                    "Failed to list resources in directory [{}] for plugin [{}]: {}",
                    directoryPath,
                    id(),
                    e.getMessage()
            );
            return List.of();
        }
    }

    /**
     * Finds all resource entries matching a specific name/path filter predicate.
     *
     * @param filter predicate tested against each entry path
     * @return unmodifiable list of matching relative entry paths
     */
    public List<String> findResources(Predicate<String> filter) {
        if (isSynthetic() || filter == null) {
            return List.of();
        }

        List<String> results = new ArrayList<>();
        try {
            for (String name : PluginResourceCache.entryNames(pluginPath)) {
                if (filter.test(name)) {
                    results.add(name);
                }
            }
            return List.copyOf(results);
        } catch (IOException e) {
            LOGGER.warn("Failed to filter resources for plugin [{}]: {}", id(), e.getMessage());
            return List.of();
        }
    }

    /**
     * Sanitizes and normalizes an internal archive resource path against directory traversal attacks.
     *
     * @param path raw resource path
     * @return clean, forward-slash separated path without leading slashes or parent traversals
     */
    private static String normalizeResourcePath(String path) {
        String sanitized = path.replace('\\', '/').strip();
        while (sanitized.startsWith("/")) {
            sanitized = sanitized.substring(1);
        }

        String[] segments = sanitized.split("/");
        List<String> cleanSegments = new ArrayList<>();
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                if (!cleanSegments.isEmpty()) {
                    cleanSegments.removeLast();
                }
            } else {
                cleanSegments.add(segment);
            }
        }
        return String.join("/", cleanSegments);
    }

    /**
     * Compares this descriptor with another object by plugin identifier and version.
     *
     * @param o object to compare with
     * @return {@code true} if the other object is a {@link PluginData} with the same ID and version
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PluginData that)) {
            return false;
        }
        return Objects.equals(id(), that.id()) && Objects.equals(metadata.version(), that.metadata.version());
    }

    /**
     * Returns a hash code derived from the plugin identifier and version.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(id(), metadata.version());
    }

    /**
     * Returns a diagnostic representation of this descriptor.
     *
     * @return string containing the plugin ID, version, and synthetic state
     */
    @Override
    public String toString() {
        return "PluginData[id='%s', version='%s', synthetic=%s]".formatted(
                id(),
                metadata.version(),
                isSynthetic()
        );
    }
}
