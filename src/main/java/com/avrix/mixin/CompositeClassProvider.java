package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Composite class bytecode provider for the Mixin subsystem.
 *
 * <p>Reads raw bytecode from the unified {@link KnotClassLoader}, the platform runtime class loader, and the system
 * class path. Lookups follow the flat classloader's parent-delegation policy so Mixin sees the same class versions
 * that the application will define. Class names may be supplied in binary ({@code a.b.C}) or internal
 * ({@code a/b/C}) form; internal names are normalized to binary form before any cache or classloader lookup.
 */
public final class CompositeClassProvider implements IClassBytecodeProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(CompositeClassProvider.class);
    private static final ClassLoader PLATFORM_CLASS_LOADER = ClassLoader.getPlatformClassLoader();

    private final Supplier<KnotClassLoader> classLoaderSupplier;
    private final boolean activeHostDelegate;

    private volatile CacheSnapshot currentSnapshot =
            new CacheSnapshot(null, -1L, new ConcurrentHashMap<>());

    /**
     * Creates a provider bound to a fixed class loader.
     *
     * @param knotClassLoader the unified flat class loader hosting game and plugin classes
     * @throws NullPointerException if {@code knotClassLoader} is null
     */
    public CompositeClassProvider(KnotClassLoader knotClassLoader) {
        this(fixedClassLoader(knotClassLoader));
    }

    private static Supplier<KnotClassLoader> fixedClassLoader(KnotClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "KnotClassLoader cannot be null");
        return () -> classLoader;
    }

    /**
     * Creates a provider that resolves the current class loader for every lookup.
     *
     * @param classLoaderSupplier supplier of the active flat class loader
     * @throws NullPointerException if {@code classLoaderSupplier} is null
     */
    public CompositeClassProvider(Supplier<KnotClassLoader> classLoaderSupplier) {
        this.classLoaderSupplier = Objects.requireNonNull(classLoaderSupplier, "Class loader supplier cannot be null");
        this.activeHostDelegate = false;
    }

    private CompositeClassProvider() {
        this.classLoaderSupplier = null;
        this.activeHostDelegate = true;
    }

    /**
     * Creates a provider that delegates every lookup to the fixed provider of the active Mixin host binding.
     *
     * @return dynamic provider following the current Mixin host class loader binding
     */
    static CompositeClassProvider forActiveHost() {
        return new CompositeClassProvider();
    }

    /**
     * Obtains raw bytecode using the flat classloader's parent-delegation policy.
     *
     * <p>Both binary names such as {@code com.example.ClassName} and internal names such as
     * {@code com/example/ClassName} are accepted; internal names are normalized to binary form before cache and
     * class loader lookups. Cached entries are reused while their source remains the first matching resource on the
     * current classpath. Adding an unrelated classpath entry therefore keeps existing entries instead of discarding
     * the whole cache.
     *
     * @param name the fully qualified class name in binary or internal form
     * @return the raw bytecode array
     * @throws NullPointerException   if {@code name} is null
     * @throws ClassNotFoundException if the class bytecode could not be found
     */
    public byte[] getClass(String name) throws ClassNotFoundException {
        Objects.requireNonNull(name, "Class name cannot be null");
        if (activeHostDelegate) {
            CompositeClassProvider current = MixinHostService.currentBytecodeProvider();
            if (current == null) {
                throw new ClassNotFoundException("No active class loader for: " + name);
            }
            return current.getClass(name);
        }
        String className = name.replace('/', '.');

        KnotClassLoader classLoader = classLoaderSupplier.get();
        if (classLoader == null) {
            throw new ClassNotFoundException("No active class loader for: " + name);
        }
        CacheSnapshot snapshot = snapshotFor(classLoader);
        long classpathVersion = classLoader.getClasspathVersion();
        boolean initiated = classLoader.isClassLoaded(className);

        CachedClass cached = snapshot.classes().get(className);
        if (cached != null && cached.classpathVersion() == classpathVersion && cached.initiated() == initiated) {
            return cached.bytes();
        }

        String resourcePath = className.replace('.', '/').concat(".class");
        if (cached != null) {
            URL currentSource = resolveSource(classLoader, className, resourcePath);
            if (currentSource != null && sameResource(currentSource, cached.source())) {
                snapshot.classes().put(className,
                        new CachedClass(currentSource, cached.bytes(), classpathVersion, initiated));
                return cached.bytes();
            }
        }

        ResolvedResource resolved = resolveResource(classLoader, className, resourcePath);
        if (resolved != null) {
            snapshot.classes().put(className,
                    new CachedClass(resolved.source(), resolved.bytes(), classpathVersion, initiated));
            return resolved.bytes();
        }

        throw new ClassNotFoundException("Bytecode not found for class: " + name);
    }

    /**
     * Reads a class into an ASM node for Mixin processing.
     *
     * @param name the fully qualified class name in binary or internal form
     * @return parsed class node
     * @throws ClassNotFoundException if the bytecode cannot be found
     * @throws IOException            if the class file cannot be read
     */
    @Override
    public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException {
        return getClassNode(name, true, 0);
    }

    /**
     * Reads a class into an ASM node for Mixin processing.
     *
     * @param name            the fully qualified class name in binary or internal form
     * @param runTransformers whether transformer processing is requested
     * @return parsed class node
     * @throws ClassNotFoundException if the bytecode cannot be found
     * @throws IOException            if the class file cannot be read
     */
    @Override
    public ClassNode getClassNode(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
        return getClassNode(name, runTransformers, 0);
    }

    /**
     * Reads a class into an ASM node for Mixin processing.
     *
     * <p>Transformer processing is irrelevant for the Avrix loader because classes are transformed by the owning
     * {@link MixinTransformer} before definition. Reader flags are forwarded to ASM unchanged so Mixin can request
     * reduced parsing such as {@link ClassReader#SKIP_CODE}.
     *
     * @param name           the fully qualified class name in binary or internal form
     * @param runTransformers whether transformer processing is requested
     * @param readerFlags    flags to pass to {@code ClassReader.accept}
     * @return parsed class node
     * @throws ClassNotFoundException if the bytecode cannot be found
     * @throws IOException            if the class file cannot be read
     */
    @Override
    public ClassNode getClassNode(String name, boolean runTransformers, int readerFlags)
            throws ClassNotFoundException, IOException {
        ClassNode classNode = new ClassNode();
        new ClassReader(getClass(name)).accept(classNode, readerFlags);
        return classNode;
    }

    /**
     * Returns the cache snapshot for the supplied loader and classpath generation.
     *
     * <p>A snapshot owns a private map. The map is retained while the loader stays the same, so a classpath change
     * does not discard unrelated entries. Cache hits validate the source URL recorded for the entry.
     *
     * @param classLoader loader used for the upcoming lookup
     * @return snapshot binding the loader, its classpath version, and the cache map for that loader
     */
    private CacheSnapshot snapshotFor(KnotClassLoader classLoader) {
        long classpathVersion = classLoader.getClasspathVersion();
        CacheSnapshot snapshot = currentSnapshot;
        if (snapshot.classLoader() == classLoader && snapshot.classpathVersion() == classpathVersion) {
            return snapshot;
        }

        synchronized (this) {
            snapshot = currentSnapshot;
            if (snapshot.classLoader() == classLoader) {
                if (snapshot.classpathVersion() == classpathVersion) {
                    return snapshot;
                }
                CacheSnapshot refreshed = new CacheSnapshot(classLoader, classpathVersion, snapshot.classes());
                currentSnapshot = refreshed;
                return refreshed;
            }
            CacheSnapshot refreshed = new CacheSnapshot(classLoader, classpathVersion, new ConcurrentHashMap<>());
            currentSnapshot = refreshed;
            return refreshed;
        }
    }

    /**
     * Resolves the first source URL for a class according to the active delegation policy.
     *
     * @param classLoader  loader used for the lookup
     * @param name         binary class name
     * @param resourcePath class resource path
     * @return first matching source URL, or {@code null} when no source exists
     */
    private URL resolveSource(KnotClassLoader classLoader, String name, String resourcePath) {
        ResolvedResource resolved = resolveResource(classLoader, name, resourcePath, false);
        return resolved == null ? null : resolved.source();
    }

    /**
     * Resolves the first readable class resource according to the active delegation policy.
     *
     * @param classLoader  loader used for the lookup
     * @param name         binary class name
     * @param resourcePath class resource path
     * @return readable resource and its bytes, or {@code null} when no readable resource exists
     */
    private ResolvedResource resolveResource(KnotClassLoader classLoader, String name, String resourcePath) {
        return resolveResource(classLoader, name, resourcePath, true);
    }

    /**
     * Resolves sources lazily, stopping at the first URL or readable bytecode.
     *
     * @param classLoader  loader used for the lookup
     * @param name         binary class name
     * @param resourcePath class resource path
     * @param readBytes    whether the resource must be readable rather than merely present
     * @return first matching resource, or {@code null}; bytes are absent for source-only lookup
     */
    private ResolvedResource resolveResource(
            KnotClassLoader classLoader, String name, String resourcePath, boolean readBytes) {
        boolean initiated = classLoader.isClassLoaded(name);
        boolean parentFirst = !initiated && classLoader.delegatesToParent(name);
        List<URL> unreadable = null;
        for (int step = 0; step < (initiated ? 1 : 5); step++) {
            URL source = initiated ? resourceUrl(classLoader, resourcePath) : switch (step) {
                case 0 -> parentFirst ? resourceUrl(classLoader.getParent(), resourcePath) : null;
                case 1 -> localResourceUrl(classLoader, resourcePath);
                case 2 -> resourceUrl(classLoader.getParent(), resourcePath);
                case 3 -> resourceUrl(PLATFORM_CLASS_LOADER, resourcePath);
                case 4 -> ClassLoader.getSystemResource(resourcePath);
                default -> throw new IllegalStateException("Unexpected resource lookup step: " + step);
            };
            if (source == null || (unreadable != null && unreadable.contains(source))) {
                continue;
            }
            if (!readBytes) {
                return new ResolvedResource(source, null);
            }
            boolean local = initiated
                    ? "jar".equals(source.getProtocol()) && classLoader.ownsClassResource(name, source)
                    : step == 1;
            byte[] bytes = readResourceBytes(classLoader, source, local);
            if (bytes != null) {
                return new ResolvedResource(source, bytes);
            }
            // Only failed reads need deduplication; successful lookup never probes later loaders.
            if (unreadable == null) {
                unreadable = new ArrayList<>(4);
            }
            unreadable.add(source);
        }
        return null;
    }

    /**
     * Resolves a local resource through the class index before scanning non-indexed entries.
     *
     * @param classLoader  flat class loader
     * @param resourcePath class resource path
     * @return local resource URL, or {@code null}
     */
    private static URL localResourceUrl(KnotClassLoader classLoader, String resourcePath) {
        URL localResource = classLoader.findIndexedResource(resourcePath);
        return localResource != null ? localResource : classLoader.findResource(resourcePath);
    }

    /**
     * Resolves a class resource URL from a class loader without propagating lookup failures.
     *
     * @param loader       loader to query, or {@code null}
     * @param resourcePath class resource path
     * @return resource URL, or {@code null}
     */
    private static URL resourceUrl(ClassLoader loader, String resourcePath) {
        if (loader == null) {
            return null;
        }
        try {
            return loader.getResource(resourcePath);
        } catch (RuntimeException e) {
            LOGGER.trace("Unable to resolve resource [{}] from loader [{}]", resourcePath, loader, e);
            return null;
        }
    }

    /**
     * Compares two resource URLs by their external form.
     *
     * @param first  first URL
     * @param second second URL
     * @return {@code true} when both URLs identify the same resource
     */
    private static boolean sameResource(URL first, URL second) {
        return first != null && second != null && first.toExternalForm().equals(second.toExternalForm());
    }

    /**
     * Reads bytecode from a selected resource URL.
     *
     * <p>Local resources resolved before class definition use the flat loader's archive cache. Resources from other
     * class loaders and resources bound to already initiated classes are read directly from their URL without
     * creating persistent file locks.
     *
     * @param classLoader loader used for the lookup
     * @param resource    resource URL, may be {@code null}
     * @param local       whether the resource belongs to the flat loader's local classpath
     * @return raw byte array, or {@code null} if the resource is absent or unreadable
     */
    private byte[] readResourceBytes(KnotClassLoader classLoader, URL resource, boolean local) {
        if (resource == null) {
            return null;
        }

        try {
            if (local) {
                return classLoader.readClassBytes(resource);
            }
            URLConnection connection = resource.openConnection();
            connection.setUseCaches(false);
            try (InputStream inputStream = connection.getInputStream()) {
                return inputStream.readAllBytes();
            }
        } catch (IOException e) {
            LOGGER.trace("Unable to read class resource [{}]", resource, e);
            return null;
        }
    }

    /**
     * Immutable cache generation owned by a single loader.
     *
     * @param classLoader      loader the cache belongs to
     * @param classpathVersion classpath version observed when the snapshot was created
     * @param classes          bytecode cache shared by all generations of the same loader
     */
    private record CacheSnapshot(
            KnotClassLoader classLoader,
            long classpathVersion,
            ConcurrentHashMap<String, CachedClass> classes
    ) {
    }

    /**
     * Cached bytecode together with the source URL and classpath version that produced it.
     *
     * @param source           resource URL used to read the bytes
     * @param bytes            raw class bytes
     * @param classpathVersion classpath version at cache time
     * @param initiated        whether the lookup was bound to an already initiated class
     */
    private record CachedClass(URL source, byte[] bytes, long classpathVersion, boolean initiated) {
    }

    /**
     * Readable class resource and its bytes.
     *
     * @param source resource URL
     * @param bytes  raw class bytes, or {@code null} when only the source URL was requested
     */
    private record ResolvedResource(URL source, byte[] bytes) {
    }
}
