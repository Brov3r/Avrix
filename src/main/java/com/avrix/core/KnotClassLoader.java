package com.avrix.core;

import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.jar.Manifest;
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

    // Only selects a single exact-size array read; larger entries remain fully supported through streaming.
    private static final int MAX_DIRECT_ENTRY_SIZE = 4 * 1024 * 1024;

    private final Set<Path> nativePaths = new CopyOnWriteArraySet<>();
    private final Set<String> registeredUrls = ConcurrentHashMap.newKeySet();
    private final Set<String> diagnosedResources = ConcurrentHashMap.newKeySet();
    private final Map<String, IndexedClassResource> classResourceIndex = new ConcurrentHashMap<>();
    private final List<IndexedClassResource> pendingClasslessUrls = new ArrayList<>(); // guarded by this
    private final Map<String, URL> definedClassResources = new ConcurrentHashMap<>();
    private final Map<String, ProtectionDomain> packageDomains = new ConcurrentHashMap<>();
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
     * Sets the transformer used for local bytecode and registered synthetic class generation.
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
     * Proven classless archives without implicit lookup dependencies do not block later class indexes.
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
     * Supplied entries are checked against the archive. An incomplete index falls back to standard classpath
     * ordering. The call has no effect once the loader is closed.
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

        final String key = normalizedUrlKey(url);

        if (registeredUrls.contains(key)) {
            LOGGER.trace("URL already registered, skipping: [{}]", formatDisplayName(url));
            return;
        }

        int urlPosition = nextUrlPosition++;
        super.addURL(url);
        registeredUrls.add(key);

        boolean indexed = false;
        if (indexClassResources && firstNonIndexedUrlPosition == Integer.MAX_VALUE) {
            verifyPendingClasslessUrls();
            indexed = (classEntries != null)
                    ? indexClassResources(url, urlPosition, classEntries, multiRelease)
                    : indexClassResources(url, urlPosition);
        } else if (!indexClassResources && firstNonIndexedUrlPosition == Integer.MAX_VALUE
                && !Boolean.TRUE.equals(multiRelease)
                && (classEntries == null || classEntries.isEmpty())
                && "file".equalsIgnoreCase(url.getProtocol())) {
            // Earlier indexes remain safe; no later index is published before these URLs are verified.
            pendingClasslessUrls.add(new IndexedClassResource(url, urlPosition));
            indexed = true;
        }
        if (!indexed) {
            firstNonIndexedUrlPosition = Math.min(firstNonIndexedUrlPosition, urlPosition);
            pendingClasslessUrls.clear();
        }
        classpathVersion.incrementAndGet();
        LOGGER.trace("Added URL to classpath: [{}]", formatDisplayName(url));
    }

    private void verifyPendingClasslessUrls() {
        for (IndexedClassResource pending : pendingClasslessUrls) {
            if (!isClasslessJar(pending.url(), null)) {
                firstNonIndexedUrlPosition = pending.urlPosition();
                break;
            }
        }
        pendingClasslessUrls.clear();
    }

    /**
     * Returns a monotonically increasing version of the registered classpath.
     *
     * <p>Consumers that cache bytecode can compare this value to invalidate caches after {@link #addURL(URL)}
     * or {@link #close()} calls.
     *
     * @return current classpath version
     */
    public long getClasspathVersion() {
        return classpathVersion.get();
    }

    /**
     * Checks whether a normalized URL is currently active on the open classpath.
     *
     * <p>The loader must be open and the normalized URL must have been registered by an earlier
     * {@link #addURL(URL)} call. Returns {@code false} after {@link #close()} even for previously registered URLs.
     *
     * @param url classpath URL to inspect
     * @return {@code true} when the loader is open and the normalized URL is registered
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    public synchronized boolean hasActiveURL(URL url) {
        String key = normalizedUrlKey(url);
        return !closed && registeredUrls.contains(key);
    }

    /**
     * Normalizes a URL into the key used for classpath registration checks.
     *
     * @param url classpath URL to normalize
     * @return normalized URI string
     * @throws NullPointerException     if {@code url} is null
     * @throws IllegalArgumentException if the URL cannot be converted to a valid URI
     */
    private static String normalizedUrlKey(URL url) {
        Objects.requireNonNull(url, "URL cannot be null");
        try {
            return url.toURI().normalize().toString();
        } catch (URISyntaxException e) {
            LOGGER.error("Invalid URI syntax for URL '{}'", url, e);
            throw new IllegalArgumentException("Invalid URI syntax in URL: " + url, e);
        }
    }

    /**
     * Checks whether this loader has already initiated a class, including parent-defined classes.
     *
     * <p>This method does not trigger loading and is safe to call from bytecode transformers.
     *
     * @param className binary class name
     * @return {@code true} when the JVM has recorded this loader as an initiating loader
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
                    LOGGER.debug("Skipping class index for JAR requiring standard lookup [{}]",
                            formatDisplayName(url));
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
                            new IndexedClassResource(indexedClassResourceUrl(jarBase, entryName), urlPosition)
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
                    LOGGER.debug("Skipping class index for JAR requiring standard lookup [{}]",
                            formatDisplayName(url));
                    return false;
                }
                if (classEntries.isEmpty()) {
                    // A supplied empty list may be incomplete; only the archive proves it cannot shadow classes.
                    return hasNoClassLookupEntries(jar);
                }

                String jarBase = "jar:" + path.toUri().toASCIIString() + "!/";
                boolean indexedClass = false;
                for (String entryName : classEntries) {
                    if (entryName == null
                            || !entryName.endsWith(".class")
                            || entryName.startsWith("META-INF/")
                            || "module-info.class".equals(entryName)) {
                        continue;
                    }

                    if (jar.getJarEntry(entryName) == null) {
                        LOGGER.debug("Skipping class index with missing entry [{}] in [{}]",
                                entryName, formatDisplayName(url));
                        return false;
                    }
                    classResourceIndex.putIfAbsent(
                            entryName,
                            new IndexedClassResource(indexedClassResourceUrl(jarBase, entryName), urlPosition)
                    );
                    indexedClass = true;
                }
                if (!indexedClass) {
                    return hasNoClassLookupEntries(jar);
                }
                // Every class must be covered by this URL or an earlier winner before later indexes are safe.
                return jar.stream().map(JarEntry::getName).noneMatch(name -> name.endsWith(".class/")
                        || (name.endsWith(".class") && !name.startsWith("META-INF/")
                        && !"module-info.class".equals(name) && !classResourceIndex.containsKey(name)));
            }
        } catch (Exception e) {
            LOGGER.debug("Failed to index class resources for [{}]", formatDisplayName(url), e);
            return false;
        }
    }

    private static URL indexedClassResourceUrl(String jarBase, String entryName)
            throws URISyntaxException, MalformedURLException {
        return URI.create(jarBase + encodeJarEntryPath(entryName)).toURL();
    }

    private static String encodeJarEntryPath(String entryName) throws URISyntaxException {
        for (int index = 0; index < entryName.length(); index++) {
            char character = entryName.charAt(index);
            boolean plain = (character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')
                    || character == '/' || character == '.' || character == '_'
                    || character == '-' || character == '$' || character == '~';
            if (!plain) {
                return new URI(null, null, "/" + entryName, null).toASCIIString().substring(1);
            }
        }
        return entryName;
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
            // Reusing a local definition prevents duplicate definition during recursive or concurrent resolution.
            Class<?> loadedClass = findLoadedClass(name);
            if (loadedClass != null) {
                return loadedClass;
            }

            // Shared runtime and loader types must keep the parent's class identity.
            ClassNotFoundException parentFailure = null;
            if (loadingPolicy.delegatesToParent(name)) {
                try {
                    Class<?> parentClass = getParent().loadClass(name);
                    if (resolve) {
                        resolveClass(parentClass);
                    }
                    return parentClass;
                } catch (ClassNotFoundException failure) {
                    // Fall through to local resolution when the parent cannot provide the class.
                    parentFailure = failure;
                }
            }

            // Local game/plugin definitions must pass through transformers before parent fallback can bypass them.
            try {
                Class<?> localClass = findClass(name);
                if (resolve) {
                    resolveClass(localClass);
                }
                return localClass;
            } catch (ClassNotFoundException localFailure) {
                if (parentFailure != null) {
                    // The parent was already asked for a parent-first class; do not retry it.
                    localFailure.addSuppressed(parentFailure);
                    throw localFailure;
                }

                // Platform dependencies may lack local resources even when their prefix is not reserved.
                try {
                    Class<?> parentClass = getParent().loadClass(name);
                    if (resolve) {
                        resolveClass(parentClass);
                    }
                    return parentClass;
                } catch (ClassNotFoundException fallbackFailure) {
                    localFailure.addSuppressed(fallbackFailure);
                    throw localFailure;
                }
            }
        }
    }

    /**
     * Defines transformed local bytecode or a registered synthetic class when no local resource exists.
     *
     * @param name binary name of the class
     * @return the defined class
     * @throws ClassNotFoundException if no local resource or registered synthetic definition exists
     * @throws IllegalStateException if a registered synthetic class cannot be generated
     * @throws SecurityException if the definition violates package sealing or signer consistency
     */
    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        String resourcePath = name.replace('.', '/').concat(".class");
        URL resource = findResource(resourcePath);

        if (resource == null) {
            ClassTransformer transformer = classTransformer;
            byte[] generated = closed || transformer == null ? null : transformer.generateClass(name);
            if (generated != null) {
                int separator = name.lastIndexOf('.');
                String packageName = separator < 0 ? "" : name.substring(0, separator);
                ProtectionDomain domain = packageDomains.get(packageName);
                if (domain == null) {
                    domain = new ProtectionDomain(new CodeSource(null, (CodeSigner[]) null), null, this, null);
                }
                // Generated helpers extend the hosting package, including its sealing and signer identity.
                definePackageIfNecessary(name, null, domain.getCodeSource().getLocation());
                URL generatedResource = generatedResource(name, generated);
                definedClassResources.put(name, generatedResource);
                try {
                    return defineClass(name, generated, 0, generated.length, domain);
                } catch (RuntimeException | Error failure) {
                    definedClassResources.remove(name, generatedResource);
                    throw failure;
                }
            }
            throw new ClassNotFoundException(name);
        }

        try {
            URLConnection connection = resource.openConnection();
            ClassResource classResource = readClassResource(connection);
            byte[] rawBytes = classResource.bytes();
            byte[] transformedBytes = transformClass(name, rawBytes);
            byte[] finalBytes = (transformedBytes != null) ? transformedBytes : rawBytes;

            URL codeSourceUrl = extractCodeSourceUrl(resource, connection);
            definePackageIfNecessary(name, classResource.manifest(), codeSourceUrl);
            CodeSource codeSource = new CodeSource(codeSourceUrl, classResource.codeSigners());
            ProtectionDomain domain = new ProtectionDomain(codeSource, null, this, null);

            definedClassResources.put(name, resource);
            try {
                Class<?> defined = defineClass(name, finalBytes, 0, finalBytes.length, domain);
                int separator = name.lastIndexOf('.');
                packageDomains.putIfAbsent(separator < 0 ? "" : name.substring(0, separator), domain);
                return defined;
            } catch (RuntimeException | Error failure) {
                definedClassResources.remove(name, resource);
                throw failure;
            }

        } catch (IOException e) {
            throw new ClassNotFoundException("Failed to read bytecode for: " + name, e);
        }
    }

    /**
     * Reads raw class bytes from an already selected resource URL without defining or transforming a class.
     *
     * <p>Local JAR entries selected by the URL are read through a signature-verifying archive handle owned by this
     * loader, including unshadowed multi-release entries and runtime-resolved entries selected by the
     * {@code runtime} fragment. A base URL whose entry is shadowed by a versioned entry is read through an uncached
     * stream so the exact base entry addressed by the URL is returned. Other resources use an uncached stream without
     * reading archive manifest or entry metadata.
     *
     * @param resource resource URL to read
     * @return raw resource bytes
     * @throws NullPointerException if {@code resource} is null
     * @throws IOException if the resource cannot be read
     */
    public byte[] readClassBytes(URL resource) throws IOException {
        Objects.requireNonNull(resource, "Resource URL cannot be null");
        URLConnection connection = resource.openConnection();
        connection.setUseCaches(false);
        if (connection instanceof JarURLConnection jarConnection) {
            Path jarPath = localJarPath(jarConnection.getJarFileURL());
            String entryName = jarConnection.getEntryName();
            if (jarPath != null && entryName != null) {
                JarFile jarFile = cachedJarFile(jarPath);
                JarEntry entry = requireJarEntry(jarFile, jarConnection.getJarFileURL(), entryName);
                if (entry.getRealName().equals(entryName)
                        || "runtime".equals(jarConnection.getJarFileURL().getRef())) {
                    return readEntryBytes(jarFile, entry);
                }
            }
        }
        try (InputStream inputStream = connection.getInputStream()) {
            return inputStream.readAllBytes();
        }
    }

    private static boolean isClasslessJar(URL url, Collection<String> classEntries) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return false;
        }
        try {
            if (classEntries != null && !classEntries.isEmpty()) {
                return false;
            }
            Path path = Paths.get(url.toURI());
            if (!Files.isRegularFile(path)) {
                return false;
            }
            try (JarFile jar = new JarFile(path.toFile(), false)) {
                return !requiresStandardLookup(jar) && hasNoClassLookupEntries(jar);
            }
        } catch (Exception failure) {
            LOGGER.debug("Could not verify a classless JAR [{}]", formatDisplayName(url), failure);
            return false;
        }
    }

    private static boolean hasNoClassLookupEntries(JarFile jar) {
        // Index metadata or a class-like directory is not proof of an inert classpath entry.
        if (jar.getJarEntry("META-INF/INDEX.LIST") != null) {
            return false;
        }
        return jar.stream().noneMatch(entry -> entry.getName().endsWith(".class")
                || entry.getName().endsWith(".class/"));
    }

    /**
     * Checks whether a resource is the exact source bound to a class defined by this open loader.
     *
     * @param name binary class name
     * @param resource resource returned by this loader for the initiated class
     * @return true only for the original URL instance of a local definition
     * @throws NullPointerException if the class name is null
     */
    public boolean ownsClassResource(String name, URL resource) {
        Objects.requireNonNull(name, "Class name cannot be null");
        return !closed && resource != null && definedClassResources.get(name) == resource
                && findLoadedClass(name) != null;
    }

    /**
     * Resolves resources while preserving the bytecode source of already initiated classes.
     *
     * <p>Non-class resources and classes not yet initiated retain standard parent-first resource lookup.
     * This method never initiates a class to determine its source.
     *
     * @param name resource path
     * @return the bound class resource or the first ordinary resource, or {@code null} when absent
     * @throws NullPointerException if {@code name} is null
     */
    @Override
    public URL getResource(String name) {
        if (name.endsWith(".class")) {
            String className = name.substring(0, name.length() - 6).replace('/', '.');
            Class<?> initiated = findLoadedClass(className);
            if (initiated != null) {
                return initiated.getClassLoader() == this
                        ? definedClassResources.get(className)
                        : initiated.getResource("/" + name);
            }
        }
        return super.getResource(name);
    }

    private static URL generatedResource(String name, byte[] bytes) {
        // Bytecode consumers must read the same generated definition without invoking the generator again.
        try {
            return URL.of(URI.create("avrix-generated:/" + name.replace('.', '/') + ".class"), new URLStreamHandler() {
                /**
                 * Opens the bytecode resource of an already generated class.
                 *
                 * @param url generated class resource URL
                 * @return connection exposing the generated bytecode
                 */
                @Override
                protected URLConnection openConnection(URL url) {
                    return new URLConnection(url) {
                        /**
                         * Marks this in-memory connection as connected.
                         */
                        @Override
                        public void connect() {
                            connected = true;
                        }

                        /**
                         * Returns an independent stream over the generated bytecode.
                         *
                         * @return bytecode stream owned by the caller
                         */
                        @Override
                        public InputStream getInputStream() {
                            return new ByteArrayInputStream(bytes);
                        }
                    };
                }
            });
        } catch (MalformedURLException failure) {
            throw new IllegalStateException("Cannot expose generated class resource: " + name, failure);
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
        Manifest manifest = null;
        if (connection instanceof JarURLConnection jarConnection) {
            try {
                manifest = jarConnection.getManifest();
            } catch (UnsupportedOperationException failure) {
                LOGGER.trace("JAR connection does not expose package metadata for [{}]", connection.getURL(), failure);
            }
        }
        byte[] bytes;
        try (InputStream inputStream = connection.getInputStream();
                ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(4096, inputStream.available()))) {
            inputStream.transferTo(buffer);
            bytes = buffer.toByteArray();
        }

        if (connection instanceof JarURLConnection jarConnection) {
            try {
                JarEntry entry = jarConnection.getJarEntry();
                return new ClassResource(bytes, entry == null ? null : entry.getCodeSigners(), manifest);
            } catch (IOException | RuntimeException e) {
                LOGGER.trace("Unable to read JAR entry metadata for [{}]", connection.getURL(), e);
            }
        }
        return new ClassResource(bytes, null, manifest);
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
        JarEntry entry = requireJarEntry(jarFile, connection.getJarFileURL(), entryName);

        byte[] bytes = readEntryBytes(jarFile, entry);
        return new ClassResource(bytes, entry.getCodeSigners(), jarFile.getManifest());
    }

    /**
     * Resolves a required JAR entry or reports its absence as an I/O failure.
     *
     * @param jarFile    archive holding the entry
     * @param jarFileUrl URL of the archive used in the failure message
     * @param entryName  entry name to resolve
     * @return JAR entry present in the archive
     * @throws IOException if the archive does not contain the entry
     */
    private static JarEntry requireJarEntry(JarFile jarFile, URL jarFileUrl, String entryName)
            throws IOException {
        JarEntry entry = jarFile.getJarEntry(entryName);
        if (entry == null) {
            throw new IOException("Missing JAR entry [" + entryName + "] in " + jarFileUrl);
        }
        return entry;
    }

    private static byte[] readEntryBytes(JarFile jarFile, JarEntry entry) throws IOException {
        long declaredSize = entry.getSize();
        try (InputStream inputStream = jarFile.getInputStream(entry)) {
            if (declaredSize < 0 || declaredSize > MAX_DIRECT_ENTRY_SIZE) {
                return inputStream.readAllBytes();
            }

            byte[] bytes = new byte[(int) declaredSize];
            int bytesRead = inputStream.readNBytes(bytes, 0, bytes.length);
            if (bytesRead != bytes.length) {
                // The entry ended early; discard the unused tail instead of returning zero padding.
                return Arrays.copyOf(bytes, bytesRead);
            }
            int trailing = inputStream.read();
            if (trailing == -1) {
                return bytes;
            }

            // Drain the remainder so content beyond the declared size is neither verified partially nor truncated.
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(bytes.length + 1);
            buffer.write(bytes);
            buffer.write(trailing);
            inputStream.transferTo(buffer);
            return buffer.toByteArray();
        }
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
        definePackageIfNecessary(className, null, null);
    }

    private void definePackageIfNecessary(String className, Manifest manifest, URL source) {
        int lastDot = className.lastIndexOf('.');
        if (lastDot != -1) {
            String packageName = className.substring(0, lastDot);
            Package defined = getDefinedPackage(packageName);
            if (defined == null) {
                try {
                    defined = manifest == null
                            ? definePackage(packageName, null, null, null, null, null, null, null)
                            : definePackage(packageName, manifest, source);
                } catch (IllegalArgumentException failure) {
                    defined = getDefinedPackage(packageName);
                    if (defined == null && manifest != null) {
                        throw failure;
                    }
                }
            }
            if (defined != null && defined.isSealed()) {
                if (source == null || !defined.isSealed(source)) {
                    throw new SecurityException("Sealing violation for package: " + packageName);
                }
            } else if (isSealed(packageName, manifest)) {
                throw new SecurityException("Cannot seal already defined package: " + packageName);
            }
        }
    }

    private static boolean isSealed(String packageName, Manifest manifest) {
        if (manifest == null) {
            return false;
        }
        Attributes attributes = manifest.getAttributes(packageName.replace('.', '/') + "/");
        String sealed = attributes == null ? null : attributes.getValue(Attributes.Name.SEALED);
        if (sealed == null) {
            sealed = manifest.getMainAttributes().getValue(Attributes.Name.SEALED);
        }
        return "true".equalsIgnoreCase(sealed);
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
        boolean firstClose = !closed;
        closed = true;

        List<JarFile> jarFiles;
        synchronized (jarCacheLock) {
            jarFiles = List.copyOf(cachedJarFiles.values());
            cachedJarFiles.clear();
        }

        classResourceIndex.clear();
        pendingClasslessUrls.clear();
        firstNonIndexedUrlPosition = Integer.MAX_VALUE;

        IOException failure = null;
        try {
            super.close();
        } catch (IOException exception) {
            failure = exception;
        } finally {
            if (firstClose) {
                classpathVersion.incrementAndGet();
            }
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
     * @param manifest    archive package metadata, or {@code null} for non-JAR resources
     */
    private record ClassResource(byte[] bytes, CodeSigner[] codeSigners, Manifest manifest) {
    }
}
