package com.avrix.core;

import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/**
 * Unified Flat ClassLoader for the Avrix environment, implementing the Knot architecture.
 * <p>
 * Hosts the core loader, the target game, and all external plugin JARs
 * within a single classloading domain. Intercepts class loading to apply bytecode transformations
 * on the fly via {@link ClassTransformer} and resolves native library dependencies.
 *
 * <p><b>API Note:</b> Delegates JVM internals, logging subsystems, and loader infrastructure to parent loader
 * to prevent duplicate class definitions and {@link ClassCastException} across ServiceLoader boundaries.
 */
public class KnotClassLoader extends URLClassLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger(KnotClassLoader.class);

    // Collision diagnostics scan every classpath entry per resource and are only useful while debugging.
    private static final boolean DIAGNOSE_RESOURCE_COLLISIONS =
            Boolean.getBoolean("avrix.debug.resourceCollisions");

    private final Set<Path> nativePaths = new CopyOnWriteArraySet<>();
    private final Set<String> registeredUrls = ConcurrentHashMap.newKeySet();
    private final Set<String> diagnosedResources = ConcurrentHashMap.newKeySet();
    private final Map<String, IndexedClassResource> classResourceIndex = new ConcurrentHashMap<>();
    private final Map<Path, JarFile> cachedJarFiles = new HashMap<>(); // guarded by jarCacheLock
    private final Object jarCacheLock = new Object();
    private final AtomicLong classpathVersion = new AtomicLong();
    private final ClassLoadingPolicy loadingPolicy;
    private int nextUrlPosition;
    private volatile int firstNonIndexedUrlPosition = Integer.MAX_VALUE;
    private volatile ClassTransformer classTransformer;
    private volatile boolean strictTransformationFailures = false;
    private volatile boolean closed;

    static {
        registerAsParallelCapable();
    }

    /**
     * Constructs a new {@link KnotClassLoader}.
     *
     * @param urls   initial array of URLs (game JARs, dependencies, plugins)
     * @param parent the parent class loader (typically the bootstrap/system loader)
     * @throws NullPointerException if {@code urls} or {@code parent} is null
     */
    public KnotClassLoader(URL[] urls, ClassLoader parent) {
        this(urls, parent, ClassLoadingPolicy.defaults());
    }

    /**
     * Constructs a new {@link KnotClassLoader} with an explicit classloading policy.
     *
     * @param urls          initial array of URLs (game JARs, dependencies, plugins)
     * @param parent        the parent class loader (typically the bootstrap/system loader)
     * @param loadingPolicy policy used to decide which classes are delegated to the parent
     * @throws NullPointerException if {@code urls}, {@code parent}, or {@code loadingPolicy} is null
     */
    public KnotClassLoader(URL[] urls, ClassLoader parent, ClassLoadingPolicy loadingPolicy) {
        super(new URL[0], Objects.requireNonNull(parent, "Parent ClassLoader must not be null"));
        Objects.requireNonNull(urls, "URLs array must not be null");
        this.loadingPolicy = Objects.requireNonNull(loadingPolicy, "ClassLoadingPolicy must not be null");

        for (URL url : urls) {
            addURL(url, true);
        }
    }

    /**
     * Sets the bytecode transformer applied to locally defined classes.
     *
     * @param classTransformer transformer to use, or {@code null} to disable transformation
     */
    public void setClassTransformer(ClassTransformer classTransformer) {
        this.classTransformer = classTransformer;
    }

    /**
     * Configures whether class transformation failures abort class loading.
     *
     * <p>When disabled, a transformation failure is logged and the original bytecode is used. When enabled,
     * the failure is propagated so the loader can abort startup in {@code --strict} mode.
     *
     * @param strict {@code true} to propagate transformation failures
     */
    public void setStrictTransformationFailures(boolean strict) {
        this.strictTransformationFailures = strict;
    }

    /**
     * Registers a filesystem directory containing native libraries (.dll, .so, .dylib).
     *
     * @param path directory path to register
     * @throws NullPointerException     if {@code path} is null
     * @throws IllegalArgumentException if {@code path} does not denote an existing directory
     */
    public void addNativePath(Path path) {
        Objects.requireNonNull(path, "Native path must not be null");
        Path normalized = path.toAbsolutePath().normalize();

        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("Native path must be an existing directory: " + normalized);
        }

        if (nativePaths.add(normalized)) {
            LOGGER.trace("Registered native path: [{}]", normalized);
        }
    }

    /**
     * Registers a collection of native library directories.
     *
     * @param paths collection of directory paths
     * @throws NullPointerException if {@code paths} is null
     */
    public void addNativePaths(Collection<Path> paths) {
        Objects.requireNonNull(paths, "Paths collection must not be null");
        paths.forEach(this::addNativePath);
    }

    /**
     * Resolves a native library by name against the registered native paths.
     * <p>
     * Candidate file names are checked in priority order across all registered directories. When no local
     * candidate exists, a parent {@link KnotClassLoader} is asked to resolve the library. For any other parent
     * type, {@code null} is returned so the JVM can continue its normal {@code java.library.path} lookup.
     *
     * @param libName platform-independent library name
     * @return absolute path to the resolved library, or {@code null} if no candidate exists
     * @throws NullPointerException if {@code libName} is null
     */
    @Override
    protected String findLibrary(String libName) {
        Objects.requireNonNull(libName, "Library name cannot be null");

        String mappedName = System.mapLibraryName(libName);
        List<String> lookupCandidates = List.of(
                mappedName,
                libName,
                libName + ".dll",
                libName + ".so",
                libName + ".dylib",
                "lib" + libName + ".so",
                "lib" + libName + ".dylib"
        );

        for (String candidateName : lookupCandidates) {
            for (Path dir : nativePaths) {
                Path candidateFile = dir.resolve(candidateName);
                if (Files.isRegularFile(candidateFile)) {
                    Path absolute = candidateFile.toAbsolutePath().normalize();
                    LOGGER.trace("Native library '{}' resolved to [{}]", libName, absolute);
                    return absolute.toString();
                }
            }
        }

        ClassLoader parent = getParent();
        if (parent instanceof KnotClassLoader parentKnot) {
            String fallback = parentKnot.findLibrary(libName);
            if (fallback != null) {
                LOGGER.trace("Native library '{}' resolved via parent to [{}]", libName, fallback);
                return fallback;
            }
        }

        LOGGER.warn("Native library '{}' could not be resolved in registered paths", libName);
        return null;
    }

    /**
     * Adds a URL to the local classpath unless an equivalent normalized URL is already registered.
     * <p>
     * The call has no effect once the loader is closed.
     *
     * @param url classpath URL to add
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    @Override
    public void addURL(URL url) {
        addURL(url, true);
    }

    /**
     * Adds a URL to the local classpath and optionally indexes its class entries.
     * <p>
     * Indexing trades one JAR scan for constant-time class resource lookup. It is intended for archives whose classes
     * are resolved frequently, especially plugin archives that register mixins. The call has no effect once the loader
     * is closed.
     *
     * @param url                 classpath URL to add
     * @param indexClassResources whether class entries of a file-based JAR should be indexed
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    public synchronized void addURL(URL url, boolean indexClassResources) {
        addURLInternal(url, indexClassResources, null, null);
    }

    /**
     * Adds a URL to the local classpath and optionally indexes the provided class entries.
     * <p>
     * Passing pre-collected class entries avoids rescanning the JAR. Its manifest is still checked to preserve
     * standard classpath ordering. The call has no effect once the loader is closed.
     *
     * @param url                 classpath URL to add
     * @param indexClassResources whether class entries of a file-based JAR should be indexed
     * @param classEntries        class resource paths, or {@code null} to scan the JAR
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    public synchronized void addURL(URL url, boolean indexClassResources, Collection<String> classEntries) {
        addURLInternal(url, indexClassResources, classEntries, null);
    }

    /**
     * Adds a URL to the local classpath and indexes the provided class entries with a known multi-release flag.
     *
     * <p>The manifest is still checked for additional classpath entries that must retain standard lookup ordering.
     * The call has no effect once the loader is closed.
     *
     * @param url                 classpath URL to add
     * @param indexClassResources whether class entries of a file-based JAR should be indexed
     * @param classEntries        class resource paths, or {@code null} to scan the JAR
     * @param multiRelease        whether the archive is a multi-release JAR
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    public synchronized void addURL(
            URL url,
            boolean indexClassResources,
            Collection<String> classEntries,
            boolean multiRelease
    ) {
        addURLInternal(url, indexClassResources, classEntries, multiRelease);
    }

    private void addURLInternal(
            URL url,
            boolean indexClassResources,
            Collection<String> classEntries,
            Boolean multiRelease
    ) {
        Objects.requireNonNull(url, "URL cannot be null");
        if (closed) {
            LOGGER.trace("Class loader is closed, ignoring URL: [{}]", formatDisplayName(url));
            return;
        }

        final String key;
        try {
            key = url.toURI().normalize().toString();
        } catch (URISyntaxException e) {
            LOGGER.error("Invalid URI syntax for URL '{}'", url, e);
            throw new IllegalArgumentException("Invalid URI syntax in URL: " + url, e);
        }

        if (!registeredUrls.add(key)) {
            LOGGER.trace("URL already registered, skipping: [{}]", formatDisplayName(url));
            return;
        }

        int urlPosition = nextUrlPosition++;
        super.addURL(url);

        boolean indexed = false;
        if (indexClassResources) {
            indexed = (classEntries != null)
                    ? indexClassResources(url, urlPosition, classEntries, multiRelease)
                    : indexClassResources(url, urlPosition);
        }
        if (!indexed) {
            firstNonIndexedUrlPosition = Math.min(firstNonIndexedUrlPosition, urlPosition);
        }
        classpathVersion.incrementAndGet();
        LOGGER.trace("Added URL to classpath: [{}]", formatDisplayName(url));
    }

    /**
     * Returns a monotonically increasing version of the registered classpath.
     *
     * <p>Consumers that cache bytecode can compare this value to invalidate caches after {@link #addURL(URL)} calls.
     *
     * @return current classpath version
     */
    public long getClasspathVersion() {
        return classpathVersion.get();
    }

    /**
     * Checks whether a class has already been defined by this class loader.
     *
     * <p>This method does not trigger loading and is safe to call from bytecode transformers.
     *
     * @param className binary class name
     * @return {@code true} when the class is already defined locally
     * @throws NullPointerException if {@code className} is null
     */
    public boolean isClassLoaded(String className) {
        Objects.requireNonNull(className, "Class name cannot be null");
        return findLoadedClass(className) != null;
    }

    /**
     * Checks whether a class name is delegated to the parent classloader by the active policy.
     *
     * @param className binary class name
     * @return {@code true} when the class must be loaded by the parent
     * @throws NullPointerException if {@code className} is null
     */
    public boolean delegatesToParent(String className) {
        return loadingPolicy.delegatesToParent(className);
    }

    /**
     * Returns an indexed local class resource without scanning non-indexed classpath entries.
     *
     * @param resourcePath class resource path such as {@code "zombie/core/Core.class"}
     * @return indexed resource URL, or {@code null} when no safe indexed entry exists
     */
    public URL findIndexedResource(String resourcePath) {
        IndexedClassResource indexedResource = classResourceIndex.get(resourcePath);
        if (indexedResource != null && indexedResource.urlPosition() < firstNonIndexedUrlPosition) {
            return indexedResource.url();
        }
        return null;
    }

    /**
     * Indexes class entries of a file-based JAR for fast resource lookup.
     *
     * @param url         JAR URL to index
     * @param urlPosition zero-based position of the URL in the classpath
     * @return {@code true} if the URL was indexed, {@code false} if it is not a regular file-based JAR
     */
    private boolean indexClassResources(URL url, int urlPosition) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return false;
        }

        try {
            Path path = Paths.get(url.toURI());
            if (!Files.isRegularFile(path)) {
                return false;
            }

            String jarBase = "jar:" + path.toUri().toASCIIString() + "!/";
            try (JarFile jar = new JarFile(path.toFile(), false)) {
                if (requiresStandardLookup(jar)) {
                    LOGGER.debug("Skipping class index for JAR requiring standard lookup [{}]", formatDisplayName(url));
                    return false;
                }

                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) {
                        continue;
                    }

                    String entryName = entry.getName();
                    if (!entryName.endsWith(".class")
                            || entryName.startsWith("META-INF/")
                            || "module-info.class".equals(entryName)) {
                        continue;
                    }

                    classResourceIndex.putIfAbsent(
                            entryName,
                            new IndexedClassResource(URI.create(jarBase + entryName).toURL(), urlPosition)
                    );
                }
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug("Failed to index class resources for [{}]", formatDisplayName(url), e);
            return false;
        }
    }

    /**
     * Indexes pre-collected class entries after checking the archive manifest.
     *
     * @param url          JAR URL to index
     * @param urlPosition  zero-based position of the URL in the classpath
     * @param classEntries class resource paths collected from the archive
     * @return {@code true} if the URL was indexed, {@code false} if it is not a regular file-based JAR
     */
    private boolean indexClassResources(
            URL url,
            int urlPosition,
            Collection<String> classEntries,
            Boolean multiRelease
    ) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return false;
        }

        try {
            Path path = Paths.get(url.toURI());
            if (!Files.isRegularFile(path)) {
                return false;
            }

            if (Boolean.TRUE.equals(multiRelease)) {
                LOGGER.debug("Skipping class index for multi-release JAR [{}]", formatDisplayName(url));
                return false;
            }
            try (JarFile jar = new JarFile(path.toFile(), false)) {
                if (requiresStandardLookup(jar)) {
                    LOGGER.debug("Skipping class index for JAR requiring standard lookup [{}]", formatDisplayName(url));
                    return false;
                }
            }

            String jarBase = "jar:" + path.toUri().toASCIIString() + "!/";
            for (String entryName : classEntries) {
                if (entryName == null
                        || !entryName.endsWith(".class")
                        || entryName.startsWith("META-INF/")
                        || "module-info.class".equals(entryName)) {
                    continue;
                }

                classResourceIndex.putIfAbsent(
                        entryName,
                        new IndexedClassResource(URI.create(jarBase + entryName).toURL(), urlPosition)
                );
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug("Failed to index class resources for [{}]", formatDisplayName(url), e);
            return false;
        }
    }

    private static boolean requiresStandardLookup(JarFile jar) throws IOException {
        if (jar.isMultiRelease()) {
            return true;
        }
        var manifest = jar.getManifest();
        String classPath = manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
        // Manifest dependencies are searched before later URLs, including URLs with indexed classes.
        return classPath != null && !classPath.isBlank();
    }

    /**
     * Loads a class using local-first resolution with explicit parent delegation for protected prefixes.
     * <p>
     * Classes under the parent-delegated prefixes are loaded by the parent class loader. All other classes
     * are resolved locally first and fall back to the parent when no local definition exists.
     *
     * @param name    binary name of the class
     * @param resolve whether to resolve the class after loading
     * @return the loaded class
     * @throws ClassNotFoundException if the class cannot be found locally or by the parent
     */
    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            // Check if class was already loaded in this ClassLoader
            Class<?> loadedClass = findLoadedClass(name);
            if (loadedClass != null) {
                return loadedClass;
            }

            // Delegate strict JVM runtime and protected loader/logging libraries directly to the parent
            if (loadingPolicy.delegatesToParent(name)) {
                try {
                    return getParent().loadClass(name);
                } catch (ClassNotFoundException _) {
                    // Fall through to local resolution when the parent cannot provide the class.
                }
            }

            // Transform and define class locally in this Knot domain (game classes, plugins, javax.*, etc.)
            try {
                Class<?> localClass = findClass(name);
                if (resolve) {
                    resolveClass(localClass);
                }
                return localClass;
            } catch (ClassNotFoundException _) {
                // Fallback to parent ClassLoader for other platform dependencies
                return super.loadClass(name, resolve);
            }
        }
    }

    /**
     * Finds and defines a class from local classpath resources, applying mixin transformations before definition.
     *
     * @param name binary name of the class
     * @return the defined class
     * @throws ClassNotFoundException if no class resource exists for the given name
     */
    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        String resourcePath = name.replace('.', '/').concat(".class");
        URL resource = findResource(resourcePath);

        if (resource == null) {
            throw new ClassNotFoundException(name);
        }

        try {
            URLConnection connection = resource.openConnection();
            ClassResource classResource = readClassResource(connection);
            byte[] rawBytes = classResource.bytes();
            byte[] transformedBytes = transformClass(name, rawBytes);
            byte[] finalBytes = (transformedBytes != null) ? transformedBytes : rawBytes;

            definePackageIfNecessary(name);

            URL codeSourceUrl = extractCodeSourceUrl(resource, connection);
            CodeSource codeSource = new CodeSource(codeSourceUrl, classResource.codeSigners());
            ProtectionDomain domain = new ProtectionDomain(codeSource, null, this, null);

            return defineClass(name, finalBytes, 0, finalBytes.length, domain);

        } catch (IOException e) {
            throw new ClassNotFoundException("Failed to read bytecode for: " + name, e);
        }
    }

    /**
     * Finds a local resource and reports it when the same path exists in multiple classpath entries.
     *
     * @param name resource path
     * @return first matching local resource, or {@code null} when none exists
     */
    @Override
    public URL findResource(String name) {
        IndexedClassResource indexedResource = classResourceIndex.get(name);
        URL resource;
        if (indexedResource != null && indexedResource.urlPosition() < firstNonIndexedUrlPosition) {
            resource = indexedResource.url();
        } else {
            resource = super.findResource(name);
        }

        if (resource != null) {
            diagnoseResourceCollisions(name);
        }
        return resource;
    }

    /**
     * Logs a warning when a resource path is present in more than one classpath entry.
     *
     * @param resourcePath resource path to inspect
     */
    private void diagnoseResourceCollisions(String resourcePath) {
        if (!DIAGNOSE_RESOURCE_COLLISIONS) {
            return;
        }
        if (!diagnosedResources.add(resourcePath)) {
            return;
        }

        try {
            Enumeration<URL> resources = findResources(resourcePath);
            Set<String> locations = new LinkedHashSet<>();
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                try {
                    locations.add(url.toURI().normalize().toString());
                } catch (URISyntaxException _) {
                    locations.add(url.toExternalForm());
                }
            }

            if (locations.size() > 1) {
                LOGGER.warn("Resource [{}] exists in multiple classpath entries: {}", resourcePath, locations);
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to inspect resource collisions for [{}]", resourcePath, e);
        }
    }

    /**
     * Reads class bytes together with the code signers declared by a signed JAR entry.
     * <p>
     * Cached handles avoid reopening the archive for every class. This is especially important for
     * multi-release JARs, which cannot use the class index and are resolved through the standard
     * URL lookup. Non-local JARs keep the original stream behavior. Handles are released by {@link #close()}.
     *
     * @param connection the opened resource connection
     * @return raw class bytes and their code signers, or {@code null} signers for unsigned resources
     * @throws IOException if reading the resource stream fails
     */
    private ClassResource readClassResource(URLConnection connection) throws IOException {
        if (connection instanceof JarURLConnection jarConnection) {
            Path jarPath = localJarPath(jarConnection.getJarFileURL());
            if (jarPath != null && jarConnection.getEntryName() != null) {
                return readJarEntryBytes(jarConnection, jarPath);
            }
        }

        connection.setUseCaches(false);
        byte[] bytes;
        try (InputStream inputStream = connection.getInputStream();
                ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(4096, inputStream.available()))) {
            inputStream.transferTo(buffer);
            bytes = buffer.toByteArray();
        }

        if (connection instanceof JarURLConnection jarConnection) {
            try {
                JarEntry entry = jarConnection.getJarEntry();
                return new ClassResource(bytes, entry == null ? null : entry.getCodeSigners());
            } catch (IOException | RuntimeException e) {
                LOGGER.trace("Unable to read JAR entry metadata for [{}]", connection.getURL(), e);
            }
        }
        return new ClassResource(bytes, null);
    }

    /**
     * Reads a class entry through a JAR handle owned by this class loader.
     *
     * @param connection JAR connection that identifies the archive and entry
     * @param jarPath    absolute path of the local archive
     * @return raw entry bytes and their code signers
     * @throws IOException if the entry or archive cannot be read
     */
    private ClassResource readJarEntryBytes(JarURLConnection connection, Path jarPath) throws IOException {
        String entryName = connection.getEntryName();
        if (entryName == null) {
            throw new IOException("Missing JAR entry name: " + connection.getURL());
        }

        JarFile jarFile = cachedJarFile(jarPath);
        JarEntry entry = jarFile.getJarEntry(entryName);
        if (entry == null) {
            throw new IOException("Missing JAR entry [" + entryName + "] in " + connection.getJarFileURL());
        }

        byte[] bytes;
        try (InputStream inputStream = jarFile.getInputStream(entry);
                ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(4096, inputStream.available()))) {
            inputStream.transferTo(buffer);
            bytes = buffer.toByteArray();
        }
        return new ClassResource(bytes, entry.getCodeSigners());
    }

    /**
     * Converts a JAR file URL to an absolute local path.
     *
     * <p>The path is neither lexically normalized nor resolved through the file system, so the OS applies
     * the same symbolic link and {@code ..} handling as the standard URL lookup. Distinct aliases of the
     * same archive may therefore get separate cached handles; each one is closed by {@link #close()}.
     *
     * @param jarFileUrl URL of the archive
     * @return absolute local path, or {@code null} when the archive is not a local file
     */
    private static Path localJarPath(URL jarFileUrl) {
        if (!"file".equalsIgnoreCase(jarFileUrl.getProtocol())) {
            return null;
        }
        try {
            return Paths.get(jarFileUrl.toURI()).toAbsolutePath();
        } catch (URISyntaxException | IllegalArgumentException _) {
            return null;
        }
    }

    /**
     * Returns a cached, signature-verifying handle for a local JAR.
     *
     * <p>The handle is configured like the JAR handle used by the standard URL lookup, so entry
     * signatures are verified during reads and multi-release entries are resolved for the runtime.
     *
     * @param path absolute path of the local archive
     * @return shared JAR handle
     * @throws IOException if the archive cannot be opened or the loader is closed
     */
    private JarFile cachedJarFile(Path path) throws IOException {
        synchronized (jarCacheLock) {
            if (closed) {
                throw new IOException("Class loader is closed, cannot read JAR: " + path);
            }

            JarFile existing = cachedJarFiles.get(path);
            if (existing != null) {
                return existing;
            }

            JarFile created = new JarFile(
                    path.toFile(), true, ZipFile.OPEN_READ, JarFile.runtimeVersion());
            cachedJarFiles.put(path, created);
            return created;
        }
    }

    /**
     * Executes bytecode transformation through the configured {@link ClassTransformer}.
     *
     * @param className binary name of the class
     * @param rawBytes  original raw bytecode
     * @return transformed bytecode, or {@code null} if no modification occurred
     * @throws IllegalStateException if strict failure handling is enabled and transformation fails
     */
    protected byte[] transformClass(String className, byte[] rawBytes) {
        ClassTransformer transformer = this.classTransformer;
        if (transformer == null) {
            return null;
        }

        try {
            byte[] result = transformer.transform(className, rawBytes);

            if (result != null) {
                LOGGER.debug("Transformed class: [{}]", className);
            }
            return result;
        } catch (Throwable t) {
            FatalErrors.rethrowIfFatal(t);
            if (strictTransformationFailures) {
                throw new IllegalStateException("Failed to transform class: " + className, t);
            }
            LOGGER.error("Error occurred while transforming class: [{}]", className, t);
            return null;
        }
    }

    /**
     * Defines the Java package of the class if it has not been defined yet.
     *
     * @param className binary name of the target class
     */
    private void definePackageIfNecessary(String className) {
        int lastDot = className.lastIndexOf('.');
        if (lastDot != -1) {
            String packageName = className.substring(0, lastDot);
            if (getDefinedPackage(packageName) == null) {
                try {
                    definePackage(packageName, null, null, null, null, null, null, null);
                } catch (IllegalArgumentException _) {
                    // Package defined concurrently by another thread
                }
            }
        }
    }

    /**
     * Resolves the archive or folder URL for code source identification.
     *
     * <p>Reuses the connection opened for reading, so custom URL handlers are honored and the resource URL
     * does not need to be parsed or reopened.
     *
     * @param resource   the resource URL
     * @param connection the connection used to read the resource
     * @return the underlying JAR URL for JAR resources, or the original resource URL otherwise
     */
    private URL extractCodeSourceUrl(URL resource, URLConnection connection) {
        if (connection instanceof JarURLConnection jarConnection) {
            return jarConnection.getJarFileURL();
        }
        return resource;
    }

    /**
     * Closes the classpath, invalidates the class resource index, and releases every cached JAR handle.
     * <p>
     * Once closed, the loader permanently refuses to open new cached JAR handles, so a concurrent read cannot
     * reintroduce a handle that this method would never release.
     *
     * @throws IOException if closing the classpath or a cached archive fails
     */
    @Override
    public synchronized void close() throws IOException {
        closed = true;

        List<JarFile> jarFiles;
        synchronized (jarCacheLock) {
            jarFiles = List.copyOf(cachedJarFiles.values());
            cachedJarFiles.clear();
        }

        classResourceIndex.clear();
        firstNonIndexedUrlPosition = Integer.MAX_VALUE;

        IOException failure = null;
        try {
            super.close();
        } catch (IOException exception) {
            failure = exception;
        }

        for (JarFile jarFile : jarFiles) {
            try {
                jarFile.close();
            } catch (IOException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }

        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Formats a URL for logging purposes.
     *
     * @param url the URL to format
     * @return clean display representation
     */
    private static String formatDisplayName(URL url) {
        try {
            URI uri = url.toURI();
            if ("file".equalsIgnoreCase(uri.getScheme()) && uri.isAbsolute()) {
                Path path = Paths.get(uri);
                Path fileName = path.getFileName();
                if (fileName != null) {
                    return fileName.toString();
                }
            }
        } catch (URISyntaxException | IllegalArgumentException ignored) {
        }
        return url.toExternalForm();
    }

    /**
     * Indexed class resource together with the classpath position of its owning URL.
     *
     * @param url         resource URL
     * @param urlPosition zero-based classpath position of the owning URL
     */
    private record IndexedClassResource(URL url, int urlPosition) {
    }

    /**
     * Class bytes together with the code signers reported by the containing JAR entry.
     *
     * @param bytes       raw class bytes
     * @param codeSigners code signers, or {@code null} for unsigned resources
     */
    private record ClassResource(byte[] bytes, CodeSigner[] codeSigners) {
    }
}
