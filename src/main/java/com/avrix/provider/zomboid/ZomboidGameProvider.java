package com.avrix.provider.zomboid;

import com.avrix.api.GameProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginSource;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.provider.GameVersionInfo;
import com.avrix.provider.NativeLibraryLocator;
import com.avrix.provider.zomboid.approval.ZomboidApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidConsoleApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidSwingApprovalFrontend;
import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Prepares and launches the Project Zomboid client or dedicated server.
 * The provider inspects resources without loading game classes until {@link #launch(String[])}.
 * Call {@link #init(KnotClassLoader)} before launching and {@link #close()} after use.
 */
public class ZomboidGameProvider implements GameProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidGameProvider.class);
    private static final String CLIENT_ENTRYPOINT = "zombie.gameStates.MainScreenState";
    private static final String SERVER_ENTRYPOINT = "zombie.network.GameServer";
    private static final String JAVA_LIBRARY_PATH = "java.library.path";
    private static final String LWJGL_LIBRARY_PATH = "org.lwjgl.librarypath";
    private static final Map<String, String> BASE_CORE_PROPERTIES = Map.of(
            "zomboid.steam", "1",
            "zomboid.znetlog", "1"
    );

    private final NativeLibraryLocator nativeLibraryLocator = new NativeLibraryLocator();
    private final ZomboidVersionResolver versionResolver = new ZomboidVersionResolver();
    private final ZomboidEnvironmentDetector environmentDetector = new ZomboidEnvironmentDetector();
    private final ZomboidRuntimeMarker runtimeMarker = new ZomboidRuntimeMarker();
    private final ZomboidWorkingDirectoryValidator workingDirectory = new ZomboidWorkingDirectoryValidator();
    private final ZomboidStreamRedirector streams = new ZomboidStreamRedirector(LOGGER);
    private final Map<String, String> originalProperties = new HashMap<>();

    private KnotClassLoader classLoader;
    private String[] launchArgs = new String[0];
    private GameVersionInfo resolvedVersion;
    private Boolean serverEnvironmentDetected;
    private boolean initialized;

    /**
     * Constructs a new Project Zomboid game provider in an uninitialized state.
     */
    public ZomboidGameProvider() {
    }

    /**
     * Applies Project Zomboid command-line arguments before initialization.
     * The first values of properties changed by this provider are restored on close, even without initialization.
     *
     * @param args command-line arguments passed to the game
     */
    @Override
    public synchronized void configure(String[] args) {
        if (args == null) {
            return;
        }

        for (int index = 0; index < args.length; index++) {
            String argument = args[index];
            if (argument == null) {
                continue;
            }

            if ("-servername".equalsIgnoreCase(argument) && index + 1 < args.length) {
                setConfiguredProperty(ZomboidConstants.SERVER_NAME_PROPERTY, args[index + 1]);
                continue;
            }

            String serverPrefix = "-servername=";
            if (argument.regionMatches(true, 0, serverPrefix, 0, serverPrefix.length())) {
                setConfiguredProperty(
                        ZomboidConstants.SERVER_NAME_PROPERTY, argument.substring(serverPrefix.length()));
                continue;
            }

            if (argument.startsWith(ZomboidConstants.CACHE_DIR_ARGUMENT_PREFIX)) {
                setConfiguredProperty(
                        ZomboidConstants.CACHE_DIR_PROPERTY,
                        argument.substring(ZomboidConstants.CACHE_DIR_ARGUMENT_PREFIX.length()).trim()
                );
            }
        }
    }

    /**
     * Initializes the game environment with the loader classloader.
     *
     * @param classLoader flat classloader used to resolve game classes and attach libraries
     * @throws NullPointerException if {@code classLoader} is null
     * @throws IllegalStateException if an initialized provider is given a different classloader
     *                               or the selected installation is invalid
     */
    @Override
    public synchronized void init(KnotClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "KnotClassLoader cannot be null");
        if (initialized && this.classLoader != classLoader) {
            throw new IllegalStateException("An initialized provider cannot switch classloaders. Close it first.");
        }
        this.classLoader = classLoader;
        init();
    }

    /**
     * Initializes the game provider environment,
     * applies mandatory system properties, and populates the {@link KnotClassLoader} with
     * native directories and bundled library JARs.
     * <p>The JVM must be started in the game directory to resolve relative media and native resources.
     * Initialization does not change the process working directory.
     *
     * @throws IllegalStateException if no classloader has been provided or the selected installation is invalid
     */
    @Override
    public synchronized void init() {
        if (classLoader == null) {
            throw new IllegalStateException("KnotClassLoader must be provided before init()");
        }

        if (initialized) {
            LOGGER.debug("{} provider already initialized. Skipping.", getName());
            return;
        }

        LOGGER.info("Initializing game provider [{}]...", getId());

        Path launchDirectory = getLaunchDirectory();
        validateInstallation(launchDirectory);

        captureProperty(JAVA_LIBRARY_PATH);
        captureProperty(LWJGL_LIBRARY_PATH);
        try {
            Map<String, String> providerProperties = getProviderArgs();
            if (!providerProperties.isEmpty()) {
                providerProperties.keySet().forEach(this::captureProperty);
                providerProperties.forEach(System::setProperty);
                LOGGER.debug("Applied {} system properties for [{}]", providerProperties.size(), getId());
            }

            List<Path> nativePaths = getNativeLibsPath();
            if (!nativePaths.isEmpty()) {
                classLoader.addNativePaths(nativePaths);

                String combinedNativePath = nativePaths.stream()
                        .map(Path::toString)
                        .collect(Collectors.joining(File.pathSeparator));
                prependLibraryPath(LWJGL_LIBRARY_PATH, combinedNativePath);
                prependLibraryPath(JAVA_LIBRARY_PATH, combinedNativePath);

                LOGGER.debug("Registered {} native search path(s) for [{}]", nativePaths.size(), getId());
            }

            List<Path> javaLibraries = getJavaLibsPath();
            if (!javaLibraries.isEmpty()) {
                for (Path jarPath : javaLibraries) {
                    try {
                        classLoader.addURL(jarPath.toUri().toURL());
                    } catch (Exception e) {
                        LOGGER.warn("Failed to attach library JAR [{}] to classpath", jarPath, e);
                    }
                }
                LOGGER.debug("Processed {} library JAR(s) for [{}]", javaLibraries.size(), getId());
            }

            this.initialized = true;
        } catch (RuntimeException | Error e) {
            restoreSystemState();
            throw e;
        }

        LOGGER.info("Provider [{}] initialized successfully. (Environment={})", getId(), getEnvironment());
    }

    /**
     * Launches Project Zomboid by resolving and executing the static entrypoint method
     * via {@link MethodHandle} invocations within the context of {@link KnotClassLoader}.
     * With redirection enabled, runs the optional one-time game bootstrap before the entrypoint
     * so the game's logging wrappers capture the redirected streams.
     *
     * @param args arguments passed to the game, or {@code null} for an empty argument list
     * @throws IllegalStateException if initialization is incomplete, the working directory is invalid,
     *                               or game bootstrap, entrypoint resolution or execution fails
     */
    @Override
    public void launch(String[] args) {
        String entrypointClassName;
        MethodHandle mainMethodHandle;
        boolean redirectStreams;
        String[] gameArgs;
        KnotClassLoader launchClassLoader;

        // Keep the provider monitor only for setup. The game loop can run for the whole process lifetime and may
        // call System.exit() from inside main(), so holding this lock during invocation would deadlock the
        // shutdown hook.
        synchronized (this) {
            if (!initialized) {
                throw new IllegalStateException("Provider must be initialized before launch. Call init() first.");
            }
            workingDirectory.validate(getLaunchDirectory());

            this.launchArgs = (args == null) ? new String[0] : args.clone();
            gameArgs = this.launchArgs.clone();
            entrypointClassName = getEntrypoint();
            launchClassLoader = classLoader;
            redirectStreams = streams.isRedirecting();

            try {
                // Initialization must happen on invokeExact outside this monitor: a static initializer may call back
                // into the provider (or System.exit, whose shutdown hook closes the provider) and deadlock here.
                Class<?> entryClass = Class.forName(entrypointClassName, false, launchClassLoader);
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                mainMethodHandle = lookup.findStatic(
                        entryClass,
                        "main",
                        MethodType.methodType(void.class, String[].class)
                );
            } catch (NoSuchMethodException e) {
                LOGGER.error(
                        "Entrypoint [{}] does not declare public static void main(String[])",
                        entrypointClassName,
                        e
                );
                throw new IllegalStateException("Entrypoint missing main method: " + entrypointClassName, e);
            } catch (Throwable throwable) {
                FatalErrors.rethrowIfFatal(throwable);
                LOGGER.error(
                        "Failed to resolve entrypoint [{}] for provider [{}]",
                        entrypointClassName,
                        getId(),
                        throwable
                );
                throw new IllegalStateException("Game entrypoint resolution failed: " + getId(), throwable);
            }
        }

        Thread currentThread = Thread.currentThread();
        ClassLoader previousContextLoader = currentThread.getContextClassLoader();

        try {
            currentThread.setContextClassLoader(launchClassLoader);

            LOGGER.info("Launching {} (env={}, version={}) via [{}]",
                    getName(), getEnvironment(), getNormalizedVersion(), entrypointClassName);

            if (redirectStreams) {
                bootstrapWithRedirectedStreams(launchClassLoader);
            }
            mainMethodHandle.invokeExact(gameArgs);

        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Project Zomboid execution terminated unexpectedly via provider [{}]", getId(), throwable);
            throw new IllegalStateException("Game execution failed: " + getId(), throwable);
        } finally {
            if (currentThread.getContextClassLoader() == launchClassLoader) {
                currentThread.setContextClassLoader(previousContextLoader);
            }
        }
    }

    private void bootstrapWithRedirectedStreams(KnotClassLoader loader) throws Throwable {
        if (loader.findResource("zombie/Bootstrap.class") == null) {
            return;
        }

        // Both entrypoints call this idempotent method before wrapping the console for console.txt.
        // Run it outside the provider monitor because game initialization may call back into Avrix.
        Class<?> bootstrap = Class.forName("zombie.Bootstrap", false, loader);
        MethodHandle initialize = MethodHandles.lookup().findStatic(
                bootstrap, "bootstrap", MethodType.methodType(void.class));
        try {
            initialize.invokeExact();
        } finally {
            synchronized (this) {
                streams.reapply();
            }
        }
    }

    /**
     * Retrieves a defensive copy of the arguments supplied to the game process upon launch.
     *
     * @return cloned array of launch arguments
     */
    @Override
    public String[] getLaunchArgs() {
        return launchArgs.clone();
    }

    /**
     * Returns the human-readable display name of the game distribution.
     *
     * @return display name indicating Client or Dedicated Server topology
     */
    @Override
    public String getName() {
        return isServer() ? "Project Zomboid Dedicated Server" : "Project Zomboid";
    }

    /**
     * Returns the unique string identifier of this provider.
     *
     * @return provider identifier
     */
    @Override
    public String getId() {
        return ZomboidConstants.PROVIDER_ID;
    }

    /**
     * Returns the author attribution list of the target game.
     *
     * @return unmodifiable list of game developer entity names
     */
    @Override
    public List<String> getAuthors() {
        return List.of("The Indie Stone");
    }

    /**
     * Returns the licensing model descriptor of the target game.
     *
     * @return license identifier string
     */
    @Override
    public String getLicense() {
        return "PROPRIETARY";
    }

    /**
     * Returns official contact and documentation URLs for the target game.
     *
     * @return list of official URL endpoints
     */
    @Override
    public List<String> getContacts() {
        return List.of("https://projectzomboid.com");
    }

    /**
     * Returns the numeric game version used for dependency checks and mod discovery.
     *
     * @return the major, minor and patch components, or {@code 0.0.0} if the version cannot be determined
     */
    @Override
    public synchronized String getNormalizedVersion() {
        if (resolvedVersion == null) {
            String raw = getRawVersion();
            // A subclass can supply its own version without populating the bytecode cache.
            if (resolvedVersion == null) {
                return versionResolver.resolveNormalizedVersion(raw);
            }
        }
        return resolvedVersion.normalized();
    }

    /**
     * Reads the version from the selected game archive or class resources without loading game classes.
     * The raw and normalized versions share the same result until {@link #close()}.
     *
     * @return the version including any suffix and available revision, or {@code 0.0.0} when unavailable
     */
    @Override
    public synchronized String getRawVersion() {
        if (resolvedVersion != null) {
            return resolvedVersion.raw();
        }

        Path gameArchive = resolveGameArchive();
        if (gameArchive != null) {
            resolvedVersion = versionResolver.resolve(gameArchive);
        } else {
            ClassLoader targetLoader = (classLoader != null)
                    ? classLoader
                    : getClass().getClassLoader();
            resolvedVersion = versionResolver.resolve(targetLoader);
        }

        return resolvedVersion.raw();
    }

    /**
     * Resolves the game archive used for bytecode-level version extraction.
     *
     * @return path to {@code projectzomboid.jar}, or {@code null} when it cannot be found
     */
    private Path resolveGameArchive() {
        Path archive = javaLibrariesDirectory().resolve("projectzomboid.jar");
        if (Files.isRegularFile(archive)) {
            return archive;
        }

        LOGGER.debug("Project Zomboid archive not found at [{}]", archive);
        return null;
    }

    /**
     * Resolves the root filesystem directory hosting the Project Zomboid installation.
     * <p><b>API Note:</b> Supports overriding via {@code -Davrix.game.dir} or environment variable
     * {@code AVRIX_GAME_DIR}.
     * macOS application bundles are resolved to the directory containing the game files.
     *
     * @return absolute, normalized {@link Path} of the game installation directory
     * @throws IllegalStateException if resolution fails and no fallback directory can be determined
     */
    @Override
    public Path getLaunchDirectory() {
        String explicitDir = firstNonBlank(
                System.getProperty("avrix.game.dir"),
                System.getProperty("zomboid.dir")
        );
        if (explicitDir == null) {
            explicitDir = firstNonBlank(
                    System.getenv("AVRIX_GAME_DIR"),
                    System.getenv("ZOMBOID_DIR")
            );
        }

        if (explicitDir != null) {
            Path customPath = Path.of(explicitDir).toAbsolutePath().normalize();
            if (Files.isDirectory(customPath)) {
                return ZomboidEnvironmentDetector.resolveMacBundleGameRoot(customPath);
            }
            LOGGER.warn("Explicitly defined game directory does not exist: [{}]", customPath);
        }

        try {
            Path path = currentCodeSourcePath();
            if (path == null) {
                return Path.of(".").toAbsolutePath().normalize();
            }

            if (Files.isRegularFile(path)) {
                Path parent = path.getParent();
                return ZomboidEnvironmentDetector.resolveMacBundleGameRoot((parent != null) ? parent : path);
            }
            return ZomboidEnvironmentDetector.resolveMacBundleGameRoot(path);

        } catch (URISyntaxException e) {
            throw new IllegalStateException("Invalid URI syntax for provider CodeSource", e);
        }
    }

    /**
     * Resolves the Project Zomboid user cache directory.
     * <p>
     * Resolution order: an explicit {@code -cachedir=} override, the Java Web Start
     * {@code deployment.user.cachedir} property on non-Windows systems, and finally {@code ~/Zomboid}.
     *
     * @return normalized cache directory path
     */
    @Override
    public Path getCacheRoot() {
        String explicitCache = System.getProperty(ZomboidConstants.CACHE_DIR_PROPERTY);
        if (explicitCache != null && !explicitCache.isBlank()) {
            return Path.of(explicitCache).toAbsolutePath().normalize();
        }

        String deploymentCache = System.getProperty("deployment.user.cachedir");
        boolean windows = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT)
                .startsWith("win");
        if (!windows && deploymentCache != null && !deploymentCache.isBlank()) {
            return Path.of(deploymentCache).toAbsolutePath().normalize().resolve("Zomboid");
        }

        return Path.of(System.getProperty("user.home", ".")).resolve("Zomboid");
    }

    /**
     * Resolves the per-installation Avrix configuration directory.
     * <p>
     * The directory lives inside the game or dedicated-server root so approval decisions travel with the installation
     * instead of being stored in the operating-system user profile.
     *
     * @return normalized configuration directory path
     */
    @Override
    public Path getConfigRoot() {
        return getLaunchDirectory().resolve(".avrix").toAbsolutePath().normalize();
    }

    /**
     * Returns the binary FQCN of the main entrypoint class for the active execution environment.
     *
     * @return fully qualified binary name of the game entrypoint class
     */
    @Override
    public String getEntrypoint() {
        return isServer() ? SERVER_ENTRYPOINT : CLIENT_ENTRYPOINT;
    }

    /**
     * Resolves the execution environment ({@link Environment#SERVER} or {@link Environment#CLIENT}).
     *
     * @return active runtime environment classification
     */
    @Override
    public Environment getEnvironment() {
        return isServer() ? Environment.SERVER : Environment.CLIENT;
    }

    /**
     * Discovers and enumerates all Java library JARs required by the game classpath.
     *
     * @return sorted, unmodifiable list of absolute paths pointing to library JAR files
     */
    @Override
    public List<Path> getJavaLibsPath() {
        Path baseDirectory = javaLibrariesDirectory();

        if (!Files.isDirectory(baseDirectory)) {
            LOGGER.debug("Java libraries directory does not exist: [{}]", baseDirectory);
            return List.of();
        }

        Path loaderArchive;
        try {
            loaderArchive = currentCodeSourcePath();
        } catch (URISyntaxException e) {
            LOGGER.debug("Cannot resolve the provider archive for classpath filtering", e);
            loaderArchive = null;
        }
        List<Path> discoveredJars = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseDirectory, "*.jar")) {
            for (Path entry : stream) {
                if (Files.isRegularFile(entry) && !isSamePath(entry, loaderArchive)) {
                    discoveredJars.add(entry.toAbsolutePath().normalize());
                }
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to enumerate Java library JARs in [{}]", baseDirectory, e);
            return List.of();
        }

        discoveredJars.sort(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)));
        LOGGER.debug("Discovered {} Java library JAR(s) in [{}]", discoveredJars.size(), baseDirectory);
        return List.copyOf(discoveredJars);
    }

    private Path javaLibrariesDirectory() {
        Path launchDirectory = getLaunchDirectory();
        return isServer() ? launchDirectory.resolve("java") : launchDirectory;
    }

    /**
     * Resolves the archive or directory containing the provider implementation.
     *
     * @return normalized code-source path, or {@code null} when unavailable
     * @throws URISyntaxException if the code source URL is not a valid URI
     */
    private Path currentCodeSourcePath() throws URISyntaxException {
        CodeSource codeSource = getClass().getProtectionDomain().getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) {
            return null;
        }
        return Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
    }

    private static boolean isSamePath(Path first, Path second) {
        if (second == null) {
            return false;
        }
        try {
            return Files.isSameFile(first, second);
        } catch (IOException _) {
            return first.toAbsolutePath().normalize().equals(second);
        }
    }

    /**
     * Discovers and resolves all operating-system-specific native binary directories.
     *
     * @return unmodifiable list of absolute paths containing native libraries
     */
    @Override
    public List<Path> getNativeLibsPath() {
        List<Path> nativePaths = nativeLibraryLocator.locate(getLaunchDirectory(), isServer());
        LOGGER.debug("Discovered {} native library path(s) for [{}]", nativePaths.size(), getId());
        return nativePaths;
    }

    /**
     * Returns the map of essential JVM system properties required to run Project Zomboid.
     *
     * @return unmodifiable map of key-value system property pairs
     */
    @Override
    public Map<String, String> getProviderArgs() {
        if (isServer()) {
            Map<String, String> serverProperties = new HashMap<>(BASE_CORE_PROPERTIES);
            serverProperties.put("java.awt.headless", "true");
            return Collections.unmodifiableMap(serverProperties);
        }
        return BASE_CORE_PROPERTIES;
    }

    /**
     * Returns the Project Zomboid mod-based plugin source.
     *
     * @param strict whether discovery errors should abort startup
     * @return plugin sources backed by active Project Zomboid mods
     */
    @Override
    public List<PluginSource> getPluginSources(boolean strict) {
        return List.of(ZomboidModPluginSource.forCacheRoot(
                getLaunchDirectory(),
                getCacheRoot(),
                getEnvironment(),
                System.getProperty(ZomboidConstants.SERVER_NAME_PROPERTY, ZomboidConstants.DEFAULT_SERVER_NAME),
                getNormalizedVersion(),
                strict
        ));
    }

    /**
     * Creates the Project Zomboid Workshop approval gate.
     * <p>
     * The environment is forwarded to the gate, which uses it to resolve the effective mixin list shown in the
     * approval window and console. Policy and frontend launch properties are captured immediately; the approval
     * store read is deferred, and frontend creation is deferred until the first unknown archive needs approval.
     * An explicitly selected console frontend for a prompting policy captures the original output before stream
     * redirection.
     *
     * @param cacheRoot   game cache supplied by the loader; approvals are stored under {@link #getConfigRoot()}
     * @param environment active runtime environment, or {@code null} to use the detected environment
     * @return Workshop approval gate
     */
    @Override
    public synchronized PluginApprovalGate createApprovalGate(Path cacheRoot, Environment environment) {
        Environment resolvedEnvironment = environment == null ? getEnvironment() : environment;
        String configuredFrontend = System.getProperty(ZomboidConstants.APPROVAL_FRONTEND_PROPERTY, "auto");
        String policyValue = System.getProperty(ZomboidConstants.PLUGIN_POLICY_PROPERTY);
        return new ZomboidPluginApprovalGate(
                getConfigRoot(),
                resolvedEnvironment,
                policyValue,
                () -> createApprovalFrontend(resolvedEnvironment, configuredFrontend),
                "console".equals(normalizeFrontendMode(configuredFrontend))
        );
    }

    /**
     * Selects the approval frontend from an already captured configuration.
     * <p>
     * {@code auto} uses the Swing window on a client. On a dedicated server it prefers an interactive console, falls
     * back to the Swing window when the original configuration and display environment allow it, and otherwise
     * denies unknown archives. The child JVM checks actual GUI usability. Explicit {@code swing},
     * {@code console}, and {@code none} values are honored on any environment.
     *
     * @param environment active runtime environment
     * @param configured  captured configured frontend value
     * @return approval frontend
     */
    private ZomboidApprovalFrontend createApprovalFrontend(Environment environment, String configured) {
        if ("auto".equals(normalizeFrontendMode(configured)) && environment == Environment.SERVER) {
            Console console = System.console();
            if (console != null && console.isTerminal()) {
                return selectApprovalFrontend(environment, configured, true, true);
            }
            return selectApprovalFrontend(environment, configured, false, isApprovalHeadless());
        }
        return selectApprovalFrontend(environment, configured, false, true);
    }

    private boolean isApprovalHeadless() {
        String property = "java.awt.headless";
        String configured = originalProperties.getOrDefault(property, System.getProperty(property));
        if (configured != null) {
            return Boolean.parseBoolean(configured);
        }
        // Initializing GraphicsEnvironment here would cache the game's forced headless state.
        // Display hints only select a candidate frontend; its separate JVM can still fail closed.
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.startsWith("win") || osName.contains("mac")) {
            return false;
        }
        String display = System.getenv("DISPLAY");
        return display == null || display.isBlank();
    }

    /**
     * Selects the approval frontend from an already resolved configuration.
     *
     * @param environment        active runtime environment
     * @param configured         configured frontend value
     * @param interactiveConsole whether standard input and output are attached to a terminal
     * @param headless           whether AWT is unavailable
     * @return approval frontend
     */
    static ZomboidApprovalFrontend selectApprovalFrontend(
            Environment environment,
            String configured,
            boolean interactiveConsole,
            boolean headless
    ) {
        String mode = normalizeFrontendMode(configured);
        if ("none".equals(mode)) {
            LOGGER.info("Plugin approval frontend: none");
            return ZomboidApprovalFrontend.denyAll();
        }
        if ("swing".equals(mode)) {
            LOGGER.info("Plugin approval frontend: swing");
            return new ZomboidSwingApprovalFrontend();
        }
        if ("console".equals(mode)) {
            LOGGER.info("Plugin approval frontend: console");
            return new ZomboidConsoleApprovalFrontend();
        }
        if ("auto".equals(mode)) {
            if (environment == Environment.SERVER) {
                if (interactiveConsole) {
                    LOGGER.info("Plugin approval frontend: console (dedicated server)");
                    return new ZomboidConsoleApprovalFrontend();
                }
                if (!headless) {
                    LOGGER.info("Plugin approval frontend: swing (dedicated server)");
                    return new ZomboidSwingApprovalFrontend();
                }
                LOGGER.info("Plugin approval frontend: none (dedicated server without console or GUI)");
                return ZomboidApprovalFrontend.denyAll();
            }
            LOGGER.info("Plugin approval frontend: swing");
            return new ZomboidSwingApprovalFrontend();
        }

        LOGGER.warn("Unknown approval frontend [{}]; pending plugins will be skipped", configured);
        return ZomboidApprovalFrontend.denyAll();
    }

    private static String normalizeFrontendMode(String configured) {
        String mode = configured == null ? "auto" : configured.trim().toLowerCase(Locale.ROOT);
        return mode.isEmpty() ? "auto" : mode;
    }

    /**
     * Validates the process working directory and creates runtime markers before game startup.
     *
     * @throws IllegalStateException if the JVM was not started in the game directory
     */
    @Override
    public void beforeLaunch() {
        validateLaunch();
        runtimeMarker.activate(getCacheRoot());
    }

    /**
     * Checks the actual process working directory before plugin initialization or game launch.
     * Linux procfs provides a read-only directory identity check when available. Elsewhere, relative Java IO
     * and an optional temporary probe check consistency without requiring a writable installation.
     * If no independent identity proof is available, a warning describes the best-effort fallback.
     * Fallback results are cached for an unchanged root until close; external native changes to OS cwd
     * cannot be reliably detected by that cached fallback.
     *
     * @throws IllegalStateException if NIO directory identity cannot be checked or available OS/relative IO evidence
     *                               contradicts the selected installation directory
     */
    @Override
    public synchronized void validateLaunch() {
        workingDirectory.validate(getLaunchDirectory());
    }

    /**
     * Removes runtime marker files after the game entrypoint returns or fails.
     */
    @Override
    public void afterLaunch() {
        runtimeMarker.deactivate();
    }

    /**
     * Intercepts and redirects {@link System#out} and {@link System#err} to the Avrix logging system.
     * Both redirected print streams and the game's byte producers use {@link Charset#defaultCharset()}.
     * The final console encoding is independent and remains the logging backend's responsibility.
     *
     * @throws IllegalStateException if stream redirection configuration fails
     */
    @Override
    public synchronized void redirectSystemStreamsToLogger() {
        streams.redirect(getId());
    }

    /**
     * Restores process-wide state changed by the provider.
     * Parsed cache and server properties are restored even when initialization did not complete.
     */
    @Override
    public synchronized void close() {
        runtimeMarker.deactivate();
        restoreSystemState();
        initialized = false;
        serverEnvironmentDetected = null;
        resolvedVersion = null;
        launchArgs = new String[0];
        workingDirectory.reset();
    }

    private void restoreSystemState() {
        try {
            streams.close();
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to restore standard streams", e);
        }
        originalProperties.forEach(ZomboidGameProvider::restoreSystemProperty);
        originalProperties.clear();
    }

    private void setConfiguredProperty(String key, String value) {
        captureProperty(key);
        System.setProperty(key, value);
    }

    private void captureProperty(String key) {
        // A stored null means the property was absent before the first change.
        if (!originalProperties.containsKey(key)) {
            originalProperties.put(key, System.getProperty(key));
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return (second != null && !second.isBlank()) ? second : null;
    }

    private void prependLibraryPath(String key, String addition) {
        String existing = originalProperties.get(key);
        System.setProperty(key, existing == null || existing.isBlank()
                ? addition : addition + File.pathSeparator + existing);
    }

    private static void restoreSystemProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * Determines whether the current installation is running in Dedicated Server topology.
     * <p>
     * Detection prefers explicit environment overrides and the launch configuration, then falls back to launch
     * scripts, marker files, installation layout, Steam metadata, and the directory name.
     *
     * @return {@code true} if running as dedicated server, {@code false} otherwise
     */
    public synchronized boolean isServer() {
        if (serverEnvironmentDetected != null) {
            return serverEnvironmentDetected;
        }

        try {
            Environment environment = environmentDetector.detect(getLaunchDirectory());
            this.serverEnvironmentDetected = environment == Environment.SERVER;
        } catch (Exception e) {
            LOGGER.warn("Failed to deduce server environment topology. Defaulting to CLIENT.", e);
            this.serverEnvironmentDetected = false;
        }

        return serverEnvironmentDetected;
    }

    /**
     * Validates that a directory looks like a Project Zomboid installation.
     *
     * @param launchDirectory candidate installation directory
     * @throws IllegalStateException if the directory does not contain recognizable game files
     */
    private void validateInstallation(Path launchDirectory) {
        if (!Files.isDirectory(launchDirectory)) {
            throw new IllegalStateException(
                    "Project Zomboid installation directory does not exist: " + launchDirectory
                            + ". Set -Davrix.game.dir or AVRIX_GAME_DIR."
            );
        }

        boolean hasGameArchive = Files.isRegularFile(launchDirectory.resolve("projectzomboid.jar"))
                || Files.isRegularFile(launchDirectory.resolve("java").resolve("projectzomboid.jar"));
        boolean hasClientLayout = ZomboidEnvironmentDetector.looksLikeClientLayout(launchDirectory)
                || environmentDetector.hasClientMarker(launchDirectory)
                || Files.isDirectory(launchDirectory.resolve("jre64"));
        boolean hasServerLayout = ZomboidEnvironmentDetector.looksLikeServerLayout(launchDirectory)
                || environmentDetector.hasServerMarker(launchDirectory);

        if (!hasGameArchive && !hasClientLayout && !hasServerLayout) {
            throw new IllegalStateException(
                    "Directory does not look like a Project Zomboid installation: " + launchDirectory
                            + ". Set -Davrix.game.dir or AVRIX_GAME_DIR to the game root."
            );
        }
    }
}
