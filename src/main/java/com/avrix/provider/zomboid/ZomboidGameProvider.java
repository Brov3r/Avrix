package com.avrix.provider.zomboid;

import com.avrix.api.GameProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginSource;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.logger.LineReadingOutputStream;
import com.avrix.provider.GameVersionInfo;
import com.avrix.provider.NativeLibraryLocator;
import com.avrix.utils.FatalErrors;
import com.avrix.provider.zomboid.approval.ZomboidApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidConsoleApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidSwingApprovalFrontend;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Production-ready Game Provider implementation for Project Zomboid (v42).
 * <p>
 * Manages the entire execution lifecycle of the game process, including bytecode-level version
 * extraction via the Java 25 ClassFile API, automatic native library topology discovery (Windows,
 * Linux, macOS), flat classpath construction, system stream redirection, and high-performance
 * launch execution via {@link MethodHandle}.
 *
 * <p><b>API Note:</b> Must be initialized via {@link #init()} prior to calling {@link #launch(String[])}.
 */
public class ZomboidGameProvider implements GameProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidGameProvider.class);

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

    private static final String CLIENT_ENTRYPOINT = "zombie.gameStates.MainScreenState";
    private static final String SERVER_ENTRYPOINT = "zombie.network.GameServer";

    private static final Map<String, String> BASE_CORE_PROPERTIES = Map.of(
            "zomboid.steam", "1",
            "zomboid.znetlog", "1"
    );

    private final NativeLibraryLocator nativeLibraryLocator = new NativeLibraryLocator();
    private final ZomboidVersionResolver versionResolver = new ZomboidVersionResolver();
    private final ZomboidEnvironmentDetector environmentDetector = new ZomboidEnvironmentDetector();

    private final ZomboidRuntimeMarker runtimeMarker = new ZomboidRuntimeMarker();
    private KnotClassLoader classLoader;
    private String[] launchArgs = new String[0];
    private Path verifiedRelativeWorkingDirectory;
    private Object verifiedRelativeDirectoryKey;

    /**
     * Initializes the game environment with the loader classloader.
     *
     * @param classLoader flat classloader used to resolve game classes and attach libraries
     * @throws NullPointerException if {@code classLoader} is null
     * @throws IllegalStateException if an initialized provider is given a different classloader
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
    private String rawVersion;
    private String normalizedVersion;
    private GameVersionInfo resolvedVersion;

    private volatile Boolean serverEnvironmentDetected;
    private volatile boolean initialized = false;
    private volatile boolean streamsRedirected = false;

    private PrintStream originalOut;
    private PrintStream originalErr;
    private PrintStream redirectedOut;
    private PrintStream redirectedErr;
    private String originalJavaLibraryPath;
    private String originalLwjglLibraryPath;
    private final Map<String, String> originalProviderProperties = new HashMap<>();
    private final Set<String> absentProviderProperties = new HashSet<>();
    private boolean systemStateCaptured = false;

    /**
     * Initializes the game provider environment,
     * applies mandatory system properties, and populates the {@link KnotClassLoader} with
     * native directories and bundled library JARs.
     * <p>The JVM must be started in the game directory to resolve relative media and native resources.
     * Initialization does not change the process working directory.
     *
     * @throws IllegalStateException if no classloader has been provided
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

        captureSystemState();
        try {
            Map<String, String> providerProperties = getProviderArgs();
            if (!providerProperties.isEmpty()) {
                captureProviderProperties(providerProperties);
                providerProperties.forEach(System::setProperty);
                LOGGER.debug("Applied {} system properties for [{}]", providerProperties.size(), getId());
            }

            List<Path> nativePaths = getNativeLibsPath();
            if (!nativePaths.isEmpty()) {
                classLoader.addNativePaths(nativePaths);

                String combinedNativePath = nativePaths.stream()
                        .map(Path::toString)
                        .reduce((a, b) -> a + File.pathSeparator + b)
                        .orElse("");
                System.setProperty("org.lwjgl.librarypath", appendPath(originalLwjglLibraryPath, combinedNativePath));
                System.setProperty("java.library.path", appendPath(originalJavaLibraryPath, combinedNativePath));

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
                LOGGER.debug("Appended {} library JAR(s) to classpath for [{}]", javaLibraries.size(), getId());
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
     *
     * @param args command line arguments passed to the game executable
     * @throws IllegalStateException if the provider has not been initialized or if execution fails
     */
    @Override
    public void launch(String[] args) {
        String entrypointClassName;
        MethodHandle mainMethodHandle;
        String[] gameArgs;
        KnotClassLoader launchClassLoader;

        // Keep the provider monitor only for setup. The game loop can run for the whole process lifetime and may
        // call System.exit() from inside main(), so holding this lock during invocation would deadlock the
        // shutdown hook.
        synchronized (this) {
            if (!initialized) {
                throw new IllegalStateException("Provider must be initialized before launch. Call init() first.");
            }
            validateWorkingDirectory();

            this.launchArgs = (args == null) ? new String[0] : args.clone();
            gameArgs = this.launchArgs.clone();
            entrypointClassName = getEntrypoint();
            launchClassLoader = classLoader;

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
     * Extracts and computes a normalized semantic version string compliant with SemVer standards.
     *
     * @return normalized semantic version string (e.g., {@code "42.20.2"})
     */
    @Override
    public synchronized String getNormalizedVersion() {
        if (normalizedVersion != null && !normalizedVersion.isBlank()) {
            return normalizedVersion;
        }

        getRawVersion();
        normalizedVersion = resolvedVersion != null
                ? resolvedVersion.normalized()
                : versionResolver.resolveNormalizedVersion(rawVersion);
        return normalizedVersion;
    }

    /**
     * Inspects game class bytecode via Java 25 ClassFile API to extract accurate raw version tokens.
     * <p><b>Implementation Note:</b> Reads {@code projectzomboid.jar} directly when possible, so game classes are never
     * loaded or initialized before launch.
     *
     * @return formatted raw version string containing major, minor, patch, and revision components
     */
    @Override
    public synchronized String getRawVersion() {
        if (rawVersion != null && !rawVersion.isBlank()) {
            return rawVersion;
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

        this.rawVersion = resolvedVersion.raw();
        return rawVersion;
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

        if (explicitDir != null && !explicitDir.isBlank()) {
            Path customPath = Paths.get(explicitDir).toAbsolutePath().normalize();
            if (Files.isDirectory(customPath)) {
                return ZomboidEnvironmentDetector.resolveMacBundleGameRoot(customPath);
            }
            LOGGER.warn("Explicitly defined game directory does not exist: [{}]", customPath);
        }

        try {
            CodeSource codeSource = getClass().getProtectionDomain().getCodeSource();
            if (codeSource == null) {
                return Paths.get(".").toAbsolutePath().normalize();
            }

            URL location = codeSource.getLocation();
            Path path = Paths.get(location.toURI()).toAbsolutePath().normalize();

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

        Path loaderArchive = currentCodeSourcePath();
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
     */
    private Path currentCodeSourcePath() {
        try {
            CodeSource codeSource = getClass().getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            return Paths.get(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
        } catch (URISyntaxException _) {
            return null;
        }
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
     * @param cacheRoot   game cache directory
     * @param environment active runtime environment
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
        String configured = absentProviderProperties.contains(property)
                ? null
                : originalProviderProperties.getOrDefault(property, System.getProperty(property));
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
    public void validateLaunch() {
        validateWorkingDirectory();
    }

    private synchronized void validateWorkingDirectory() {
        Path launchDirectory = getLaunchDirectory().toAbsolutePath().normalize();
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        try {
            if (!Files.isSameFile(workingDirectory, launchDirectory)) {
                throw workingDirectoryMismatch(launchDirectory, workingDirectory);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot verify the game working directory: " + launchDirectory, e);
        }

        if (verifyProcWorkingDirectory(launchDirectory, workingDirectory)) {
            return;
        }
        validateRelativeWorkingDirectory(launchDirectory, workingDirectory);
    }

    private boolean verifyProcWorkingDirectory(Path launchDirectory, Path workingDirectory) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")) {
            return false;
        }
        Path processDirectory = Path.of(File.separator, "proc", "self", "cwd");
        try {
            if (Files.isDirectory(processDirectory)) {
                if (!Files.isSameFile(processDirectory, launchDirectory)) {
                    throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                }
                return true;
            }
        } catch (IOException | SecurityException e) {
            LOGGER.debug("Cannot inspect process working directory through [{}]; using relative IO",
                    processDirectory, e);
        }
        return false;
    }

    private void validateRelativeWorkingDirectory(Path launchDirectory, Path workingDirectory) {
        Path resolvedRoot;
        Object directoryKey;
        try {
            resolvedRoot = launchDirectory.toRealPath();
            directoryKey = Files.readAttributes(resolvedRoot, BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot verify the game working directory: " + launchDirectory, e);
        }
        if (resolvedRoot.equals(verifiedRelativeWorkingDirectory)
                && Objects.equals(directoryKey, verifiedRelativeDirectoryKey)) {
            return;
        }

        int checkedFiles = verifyRelativeFiles(resolvedRoot, workingDirectory);
        verifyOptionalWorkingDirectoryProbe(resolvedRoot, workingDirectory, checkedFiles);
        verifiedRelativeWorkingDirectory = resolvedRoot;
        verifiedRelativeDirectoryKey = directoryKey;
    }

    private int verifyRelativeFiles(Path launchDirectory, Path workingDirectory) {
        int checkedFiles = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(launchDirectory)) {
            for (Path entry : entries) {
                if (checkedFiles == 4) {
                    break;
                }
                if (!Files.isRegularFile(entry) || !Files.isReadable(entry)) {
                    continue;
                }
                try (FileInputStream absolute = new FileInputStream(entry.toFile())) {
                    byte[] expected = absolute.readNBytes(4096);
                    long expectedSize = absolute.getChannel().size();
                    // This checks the supported JVM's relative IO behavior, not a portable OS-cwd API.
                    try (FileInputStream relative = new FileInputStream(entry.getFileName().toString())) {
                        if (relative.getChannel().size() != expectedSize
                                || !Arrays.equals(expected, relative.readNBytes(4096))) {
                            throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("Relative Java IO cannot read installation file ["
                                + entry + "]. Change directory to the game root before starting Java.", e);
                    }
                    checkedFiles++;
                } catch (IOException | SecurityException e) {
                    LOGGER.debug("Cannot inspect working-directory reference file [{}]", entry, e);
                }
            }
        } catch (IOException | SecurityException e) {
            LOGGER.debug("Cannot enumerate working-directory reference files in [{}]", launchDirectory, e);
        }
        return checkedFiles;
    }

    private void verifyOptionalWorkingDirectoryProbe(
            Path launchDirectory, Path workingDirectory, int checkedFiles) {
        Path probe = null;
        try {
            byte[] expected = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
            try {
                probe = Files.createTempFile(launchDirectory, ".avrix-cwd-", ".tmp");
                Files.write(probe, expected);
            } catch (IOException | SecurityException e) {
                LOGGER.warn("Cannot create optional working-directory probe in [{}]. Continuing after {} relative IO "
                                + "file check(s); matching samples do not prove directory identity. Verify the actual "
                                + "process working directory; -Duser.dir does not change it.",
                        launchDirectory, checkedFiles, e);
                return;
            }
            try (FileInputStream input = new FileInputStream(probe.getFileName().toString())) {
                if (!Arrays.equals(expected, input.readNBytes(expected.length + 1))) {
                    throw workingDirectoryMismatch(launchDirectory, workingDirectory);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Relative Java IO cannot read the working-directory probe for ["
                    + launchDirectory + "]. Change directory to the game root before starting Java. "
                    + "Setting user.dir is not sufficient.", e);
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException | SecurityException e) {
                    LOGGER.warn("Failed to remove working-directory verification file [{}]", probe, e);
                }
            }
        }
    }

    private static IllegalStateException workingDirectoryMismatch(Path launchDirectory, Path workingDirectory) {
        return new IllegalStateException("Project Zomboid requires the JVM working directory to be ["
                + launchDirectory + "]; the NIO default directory is [" + workingDirectory
                + "]. Change directory to the game root before starting Java, or set the IDE working directory. "
                + "Setting user.dir or avrix.game.dir does not change the process working directory.");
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
        if (streamsRedirected) {
            return;
        }

        LOGGER.info("Redirecting standard output and error streams to Avrix logging subsystem...");

        PrintStream previousOut = System.out;
        PrintStream previousErr = System.err;
        Charset charset = producerCharset();
        PrintStream newOut = null;
        PrintStream newErr = null;
        try {
            newOut = new PrintStream(
                    new LineReadingOutputStream(ZomboidLogLineParser.forGameOutput(
                            LOGGER::error,
                            LOGGER::warn,
                            LOGGER::info,
                            LOGGER::debug,
                            LOGGER::trace,
                            LOGGER::info
                    ), charset, false),
                    true,
                    charset
            );

            newErr = new PrintStream(
                    new LineReadingOutputStream(ZomboidLogLineParser.forGameOutput(
                            LOGGER::error,
                            LOGGER::warn,
                            LOGGER::error,
                            LOGGER::debug,
                            LOGGER::trace,
                            LOGGER::error
                    ), charset, false),
                    true,
                    charset
            );

            System.setOut(newOut);
            System.setErr(newErr);
            this.originalOut = previousOut;
            this.originalErr = previousErr;
            this.redirectedOut = newOut;
            this.redirectedErr = newErr;
            this.streamsRedirected = true;
        } catch (Exception e) {
            closeQuietly(newOut);
            closeQuietly(newErr);
            System.setOut(previousOut);
            System.setErr(previousErr);
            LOGGER.error("Failed to redirect system IO streams", e);
            throw new IllegalStateException("Failed to configure stream redirection for: " + getId(), e);
        }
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
        rawVersion = null;
        normalizedVersion = null;
        resolvedVersion = null;
        launchArgs = new String[0];
        verifiedRelativeWorkingDirectory = null;
        verifiedRelativeDirectoryKey = null;
    }

    private void restoreSystemState() {
        try {
            restoreSystemStreams();
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to restore standard streams", e);
        }
        restoreProviderProperties();
        if (!systemStateCaptured) {
            return;
        }

        restoreSystemProperty("java.library.path", originalJavaLibraryPath);
        restoreSystemProperty("org.lwjgl.librarypath", originalLwjglLibraryPath);

        originalJavaLibraryPath = null;
        originalLwjglLibraryPath = null;
        systemStateCaptured = false;
    }

    private void captureSystemState() {
        if (systemStateCaptured) {
            return;
        }
        originalJavaLibraryPath = System.getProperty("java.library.path");
        originalLwjglLibraryPath = System.getProperty("org.lwjgl.librarypath");
        systemStateCaptured = true;
    }

    private void captureProviderProperties(Map<String, String> properties) {
        for (String key : properties.keySet()) {
            captureProviderProperty(key);
        }
    }

    private void setConfiguredProperty(String key, String value) {
        captureProviderProperty(key);
        System.setProperty(key, value);
    }

    private void captureProviderProperty(String key) {
        if (originalProviderProperties.containsKey(key) || absentProviderProperties.contains(key)) {
            return;
        }
        String value = System.getProperty(key);
        if (value == null) {
            absentProviderProperties.add(key);
        } else {
            originalProviderProperties.put(key, value);
        }
    }

    private void restoreProviderProperties() {
        for (String key : absentProviderProperties) {
            System.clearProperty(key);
        }
        originalProviderProperties.forEach(System::setProperty);
        absentProviderProperties.clear();
        originalProviderProperties.clear();
    }

    private void restoreSystemStreams() {
        if (!streamsRedirected) {
            return;
        }

        flushAndClose(redirectedOut);
        flushAndClose(redirectedErr);
        redirectedOut = null;
        redirectedErr = null;

        if (originalOut != null) {
            System.setOut(originalOut);
            originalOut.flush();
        }
        if (originalErr != null) {
            System.setErr(originalErr);
            originalErr.flush();
        }
        originalOut = null;
        originalErr = null;
        streamsRedirected = false;
    }

    private static Charset producerCharset() {
        return Charset.defaultCharset();
    }

    private static void flushAndClose(PrintStream stream) {
        if (stream == null) {
            return;
        }
        stream.flush();
        stream.close();
    }

    private static void closeQuietly(PrintStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (RuntimeException _) {
            // Best-effort cleanup after a failed redirection.
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return (second != null && !second.isBlank()) ? second : null;
    }

    private static String appendPath(String existing, String addition) {
        if (existing == null || existing.isBlank()) {
            return addition;
        }
        return addition + File.pathSeparator + existing;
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
