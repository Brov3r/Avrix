package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.utils.Constants;
import com.avrix.utils.FatalErrors;
import com.github.zafarkhaja.semver.Version;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/**
 * Production-ready default implementation of the {@link PluginManager} subsystem.
 * <p>
 * Orchestrates plugin discovery from disk, environment-specific filtering, dependency graph validation
 * with topological sorting rules, wildcard {@code "*"} ordering, flat classpath registration in
 * {@link KnotClassLoader}, mixin configuration loading, and entrypoint lifecycle invocation.
 */
public class DefaultPluginManager implements PluginManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultPluginManager.class);

    private static final int MAX_CLASSPATH_CONFLICT_WARNINGS = 10;
    private static final String ALREADY_LOADING_REASON = "Plugin is already being loaded";

    private final LoaderConfig config;
    private final KnotClassLoader classLoader;
    private final GameProvider gameProvider;
    private final LoaderProvider loaderProvider;
    private final MixinRegistrar mixinRegistrar;
    private final PluginScanner pluginScanner;
    private final PluginManifestParser manifestParser;
    private final PluginApprovalGate approvalGate;
    private final Map<String, PluginData> plugins = new ConcurrentHashMap<>();
    private final Map<Path, String> approvedHashes = new ConcurrentHashMap<>();
    private final List<Metadata> corePlugins = new CopyOnWriteArrayList<>();
    private final List<PluginLoadResult> loadResults = new ArrayList<>();
    private final Map<String, URL> attachedPlugins = new ConcurrentHashMap<>();
    private final Map<String, AttachedArchive> attachedArchives = new ConcurrentHashMap<>();
    private final Set<String> mixinsRegisteredPlugins = ConcurrentHashMap.newKeySet();
    private final Set<String> iconlessPlugins = ConcurrentHashMap.newKeySet();
    private final Set<String> preparedPlugins = ConcurrentHashMap.newKeySet();
    private final Set<String> failedMixinPlugins = ConcurrentHashMap.newKeySet();
    private final List<String> loadedPluginOrder = new ArrayList<>();
    private final Map<String, ClasspathResourceUsage> classpathResourceUsage = new ConcurrentHashMap<>();
    private final Set<String> reportedConflictResources = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean classpathConflictLogPending = new AtomicBoolean();
    private boolean loadAllInProgress;
    private boolean preparingBatch;
    private final Object stateLock = new Object();
    private final Object loadResultsLock = new Object();
    private final Object attachmentLock = new Object();
    private final Object lifecycleLock = new Object();
    private final Map<String, Thread> pluginOwners = new HashMap<>();
    private final Map<Thread, String> pluginWaiting = new HashMap<>();
    private volatile Map<String, PluginData> cachedPlugins = Map.of();

    private volatile boolean initialized = false;
    private volatile boolean closed = false;

    /**
     * Constructs a new plugin manager that denies untrusted archives.
     * <p>
     * Archives from the trusted {@code plugins/} directory still load because they bypass approval. Use the overload
     * with an explicit {@link PluginApprovalGate} to allow archives discovered from game mods.
     *
     * @param config         loader configuration
     * @param classLoader    flat classloader used to attach plugins and resolve classes
     * @param gameProvider   active game provider
     * @param loaderProvider loader metadata provider
     * @param mixinRegistrar registrar used for plugin mixin classes
     * @param pluginScanner  scanner used to discover plugin archives
     * @param manifestParser parser used to read plugin manifests
     * @throws NullPointerException if any dependency is null
     */
    public DefaultPluginManager(
            LoaderConfig config,
            KnotClassLoader classLoader,
            GameProvider gameProvider,
            LoaderProvider loaderProvider,
            MixinRegistrar mixinRegistrar,
            PluginScanner pluginScanner,
            PluginManifestParser manifestParser
    ) {
        this(config, classLoader, gameProvider, loaderProvider, mixinRegistrar, pluginScanner, manifestParser, null);
    }

    /**
     * Constructs a new plugin manager with an optional plugin approval gate.
     *
     * @param config          loader configuration
     * @param classLoader     flat classloader used to attach plugins and resolve classes
     * @param gameProvider    active game provider
     * @param loaderProvider  loader metadata provider
     * @param mixinRegistrar  registrar used for plugin mixin classes
     * @param pluginScanner   scanner used to discover plugin archives
     * @param manifestParser  parser used to read plugin manifests
     * @param approvalGate    approval gate, or {@code null} to deny untrusted archives
     * @throws NullPointerException if any required dependency is null
     */
    public DefaultPluginManager(
            LoaderConfig config,
            KnotClassLoader classLoader,
            GameProvider gameProvider,
            LoaderProvider loaderProvider,
            MixinRegistrar mixinRegistrar,
            PluginScanner pluginScanner,
            PluginManifestParser manifestParser,
            PluginApprovalGate approvalGate
    ) {
        this.config = Objects.requireNonNull(config, "Loader config cannot be null");
        this.classLoader = Objects.requireNonNull(classLoader, "KnotClassLoader cannot be null");
        this.gameProvider = Objects.requireNonNull(gameProvider, "GameProvider cannot be null");
        this.loaderProvider = Objects.requireNonNull(loaderProvider, "LoaderProvider cannot be null");
        this.mixinRegistrar = Objects.requireNonNull(mixinRegistrar, "Mixin registrar cannot be null");
        this.pluginScanner = Objects.requireNonNull(pluginScanner, "Plugin scanner cannot be null");
        this.manifestParser = Objects.requireNonNull(manifestParser, "Plugin manifest parser cannot be null");
        this.approvalGate = (approvalGate != null) ? approvalGate : PluginApprovalGate.trustedOnly();
    }

    /**
     * Initializes the plugin manager, creates the plugins storage directory if missing,
     * and registers core runtime metadata for the game provider, Avrix loader, and running Java runtime.
     *
     * @throws IllegalStateException if the manager is initialized or closed, the plugin path is not a directory,
     *                               a provider claims the reserved Java runtime ID, or the game and loader providers
     *                               claim the same plugin ID
     * @throws UncheckedIOException if the plugins directory cannot be created
     */
    @Override
    public synchronized void init() {
        if (closed) {
            throw new IllegalStateException("PluginManager is closed");
        }
        if (initialized) {
            throw new IllegalStateException("PluginManager is already initialized");
        }

        Path pluginsDir = config.pluginsDirectory().toAbsolutePath().normalize();
        try {
            if (Files.notExists(pluginsDir)) {
                Files.createDirectories(pluginsDir);
                LOGGER.debug("Created plugins directory: [{}]", pluginsDir);
            } else if (!Files.isDirectory(pluginsDir)) {
                throw new IllegalStateException(
                        "Path '%s' exists but is not a directory. Remove it and restart.".formatted(pluginsDir)
                );
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create plugins directory: " + pluginsDir, e);
        }

        // Build descriptors before publishing them so a failure cannot leave a partial core list behind.
        Metadata gameMetadata = gameProvider.getMetadata();
        Metadata loaderMetadata = loaderProvider.getMetadata();
        if (JavaRuntimeComponent.ID.equals(gameMetadata.id())) {
            throw new IllegalStateException(
                    "GameProvider plugin ID [java] is reserved for the Java runtime");
        }
        if (JavaRuntimeComponent.ID.equals(loaderMetadata.id())) {
            throw new IllegalStateException(
                    "LoaderProvider plugin ID [java] is reserved for the Java runtime");
        }
        if (gameMetadata.id().equals(loaderMetadata.id())) {
            throw new IllegalStateException(
                    "GameProvider and LoaderProvider cannot share plugin ID [" + gameMetadata.id() + "]");
        }
        List<Metadata> descriptors = List.of(
                gameMetadata, loaderMetadata, JavaRuntimeComponent.metadata(Runtime.version()));
        synchronized (stateLock) {
            if (closed) {
                throw new IllegalStateException("PluginManager is closed");
            }
            corePlugins.clear();
            corePlugins.addAll(descriptors);
            cachedPlugins = Map.of();
        }

        this.initialized = true;
        LOGGER.info("Plugin manager initialized successfully with {} core descriptor(s).", corePlugins.size());
    }

    /**
     * Discovers all plugin archives, filters them against the active environment,
     * resolves their topological execution order, and proceeds to load each plugin.
     *
     * @throws IllegalStateException if the manager is unavailable, another batch or another thread's direct
     *                               load is active, or a required loading phase fails
     */
    @Override
    public void loadPlugins() {
        synchronized (lifecycleLock) {
            if (loadAllInProgress || !pluginWaiting.isEmpty()
                    || pluginOwners.values().stream().anyMatch(owner -> owner != Thread.currentThread())) {
                throw new IllegalStateException("Plugin loading is already in progress");
            }
            loadAllInProgress = true;
            preparingBatch = true;
        }
        try {
            loadPluginsInternal();
        } finally {
            synchronized (lifecycleLock) {
                preparingBatch = false;
                loadAllInProgress = false;
            }
            logClasspathConflictSummary();
        }
    }

    private void loadPluginsInternal() {
        if (closed) {
            throw new IllegalStateException("PluginManager is closed");
        }
        if (!initialized) {
            throw new IllegalStateException("PluginManager is not initialized. Call init() first.");
        }

        long discoveryStart = System.nanoTime();
        resetClasspathConflicts();
        synchronized (loadResultsLock) {
            loadResults.clear();
        }
        approvedHashes.clear();
        Environment activeEnvironment = config.environment();
        Set<String> disabledPlugins = pluginScanner.readDisabledPlugins();

        List<PluginArchive> pluginArchives = pluginScanner.scanArchives();
        if (pluginArchives.isEmpty()) {
            LOGGER.debug("No plugin archives discovered in [{}]", config.pluginsDirectory());
            approvalGate.flushPending();
            return;
        }

        long parseStart = System.nanoTime();
        CandidateSet candidateSet = new CandidateSet(config.strict());
        List<ParsedPlugin> pendingCandidates = new ArrayList<>();

        for (ParsedPlugin parsedPlugin : parsePluginMetadata(pluginArchives, disabledPlugins)) {
            PluginArchive archive = parsedPlugin.archive();
            File pluginFile = archive.file();
            String pluginFileName = pluginFile.getName();

            if (parsedPlugin.disabledByFileName()) {
                LOGGER.debug("Skipping plugin archive [{}] because it is listed in {}",
                        pluginFileName, Constants.DISABLED_PLUGINS_FILE_NAME);
                recordLoadResult(PluginLoadResult.skipped(
                        pluginFileName,
                        "Disabled by " + Constants.DISABLED_PLUGINS_FILE_NAME
                ));
                continue;
            }

            if (parsedPlugin.failure() != null) {
                Throwable throwable = parsedPlugin.failure();
                LOGGER.warn("Failed to parse metadata from plugin archive [{}]. Skipping. Reason: {}",
                        pluginFileName, throwable.getMessage());
                recordLoadResult(PluginLoadResult.failed(pluginFileName, throwable));

                if (config.strict()) {
                    throw new IllegalStateException("Failed to parse plugin metadata: " + pluginFileName, throwable);
                }
                continue;
            }

            Metadata metadata = parsedPlugin.metadata();

            if (isPluginDisabled(disabledPlugins, metadata, pluginFile)) {
                LOGGER.debug(
                        "Skipping plugin [{}] because it is listed in {}",
                        metadata.id(),
                        Constants.DISABLED_PLUGINS_FILE_NAME
                );
                recordLoadResult(PluginLoadResult.skipped(
                        metadata.id(),
                        "Disabled by " + Constants.DISABLED_PLUGINS_FILE_NAME
                ));
                continue;
            }

            if (!metadata.environment().isCompatibleWith(activeEnvironment)) {
                LOGGER.debug("Skipping plugin [{}] due to environment mismatch (expected: {}, target: {})",
                        metadata.id(), activeEnvironment, metadata.environment());
                recordLoadResult(PluginLoadResult.skipped(metadata.id(), "Environment mismatch"));
                continue;
            }

            if (parsedPlugin.hashFailure() != null) {
                Throwable failure = parsedPlugin.hashFailure();
                LOGGER.warn("Failed to hash plugin [{}] archive [{}]. Skipping. Reason: {}",
                        metadata.id(), pluginFileName, failure.getMessage());
                recordLoadResult(PluginLoadResult.failed(metadata.id(), failure));
                continue;
            }

            String contentHash = parsedPlugin.sha256();
            String gateHash = archive.trusted() ? null : contentHash;
            PluginApprovalGate.Status approvalStatus = approvalGate.evaluate(archive, metadata, gateHash);
            if (approvalStatus == PluginApprovalGate.Status.APPROVED) {
                if (!archive.trusted() && contentHash != null) {
                    approvedHashes.put(archiveHashKey(pluginFile.toPath()), contentHash);
                }
                if (!candidateSet.add(parsedPlugin)) {
                    recordLoadResult(PluginLoadResult.skipped(metadata.id(), "Duplicate plugin identifier"));
                }
            } else if (approvalStatus == PluginApprovalGate.Status.PENDING) {
                pendingCandidates.add(parsedPlugin);
            } else {
                LOGGER.info("Skipping plugin [{}] from source [{}]: Denied by plugin policy",
                        metadata.id(), archive.sourceId());
                recordLoadResult(PluginLoadResult.skipped(metadata.id(), "Denied by plugin policy"));
            }
        }

        try {
            approvalGate.flushPending();
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Failed to resolve pending plugin approvals; unapproved archives will be skipped", throwable);
        }

        for (ParsedPlugin parsedPlugin : pendingCandidates) {
            PluginArchive archive = parsedPlugin.archive();
            Metadata metadata = parsedPlugin.metadata();
            File pluginFile = archive.file();

            String currentHash;
            try {
                currentHash = hashArchive(pluginFile.toPath());
            } catch (IOException e) {
                LOGGER.warn("Failed to re-hash pending plugin [{}] archive [{}]. Skipping. Reason: {}",
                        metadata.id(), pluginFile.getName(), e.getMessage());
                recordLoadResult(PluginLoadResult.failed(metadata.id(), e));
                continue;
            }
            if (!parsedPlugin.sha256().equals(currentHash)) {
                LOGGER.warn("Plugin [{}] archive [{}] changed while approval was pending; "
                                + "skipping it for this launch",
                        metadata.id(), pluginFile);
                recordLoadResult(PluginLoadResult.skipped(metadata.id(), "Archive changed during approval"));
                continue;
            }

            String gateHash = archive.trusted() ? null : currentHash;
            PluginApprovalGate.Status approvalStatus = approvalGate.evaluate(archive, metadata, gateHash);
            if (approvalStatus == PluginApprovalGate.Status.APPROVED) {
                if (!archive.trusted()) {
                    approvedHashes.put(archiveHashKey(pluginFile.toPath()), currentHash);
                }
                if (!candidateSet.add(parsedPlugin)) {
                    recordLoadResult(PluginLoadResult.skipped(metadata.id(), "Duplicate plugin identifier"));
                }
            } else {
                String reason = approvalStatus == PluginApprovalGate.Status.PENDING
                        ? "Pending approval"
                        : "Denied by plugin policy";
                recordLoadResult(PluginLoadResult.skipped(metadata.id(), reason));
            }
        }

        for (Metadata candidate : candidateSet.candidates) {
            PluginData active = plugins.get(candidate.id());
            if (active != null && !active.metadata().version().equals(candidate.version())) {
                String activeVersion = active.metadata().version();
                LOGGER.info(
                        "Ignoring candidate plugin [{}] version [{}]: active version [{}] is already loaded",
                        candidate.id(), candidate.version(), activeVersion
                );
                recordLoadResult(PluginLoadResult.skipped(
                        candidate.id(),
                        "Active version " + activeVersion + " already loaded; candidate version "
                                + candidate.version() + " ignored"
                ));
            }
        }

        long resolveStart = System.nanoTime();
        List<Metadata> sortedPlugins;
        try {
            List<Metadata> resolutionCandidates = runtimeCandidates(candidateSet.candidates);
            try {
                sortedPlugins = resolvePluginLoadOrder(resolutionCandidates);
            } catch (IllegalStateException failure) {
                if (config.strict()) {
                    throw failure;
                }
                sortedPlugins = new DependencyResolver(corePlugins, false)
                        .resolveAvailable(resolutionCandidates, this::recordLoadResult);
            }
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Failed to resolve plugin load order", throwable);
            Set<String> reportedActive = new LinkedHashSet<>();
            for (Metadata candidate : candidateSet.candidates) {
                if (plugins.containsKey(candidate.id()) && reportedActive.add(candidate.id())) {
                    recordLoadResult(PluginLoadResult.loaded(candidate.id()));
                } else if (corePlugins.stream().noneMatch(core -> core.id().equals(candidate.id()))) {
                    recordLoadResult(PluginLoadResult.failed(candidate.id(), throwable));
                }
            }

            if (config.strict()) {
                throw new IllegalStateException("Failed to resolve plugin load order", throwable);
            }
            logLoadSummary();
            return;
        }

        long attachStart = System.nanoTime();
        List<PluginData> attachedContainers = new ArrayList<>(sortedPlugins.size());
        for (Metadata resolved : sortedPlugins) {
            ParsedPlugin selected = candidateSet.selected.get(resolved.id());
            Metadata meta = selected != null ? selected.metadata() : resolved;
            if (corePlugins.stream().anyMatch(core -> core.id().equals(meta.id()))) {
                continue;
            }

            if (plugins.containsKey(meta.id())) {
                recordLoadResult(PluginLoadResult.loaded(meta.id()));
                continue;
            }

            if (skipReentrantLoad(meta.id())) {
                continue;
            }

            if (skipUnavailableDependencies(meta, attachedPlugins.keySet(), "attached")) {
                continue;
            }

            File pluginFile = selected != null ? selected.archive().file() : null;
            boolean iconPresent = selected != null && selected.iconPresent();
            if (!iconPresent) {
                iconlessPlugins.add(meta.id());
            }
            PluginData container = new PluginData(
                    pluginFile,
                    buildIconUri(pluginFile, iconPresent),
                    null,
                    meta
            );

            try {
                acquirePluginOwnership(meta.id(), false);
                try {
                    if (closed) {
                        throw new IllegalStateException("PluginManager is closed");
                    }
                    if (attachPlugin(container, selected)) {
                        attachedContainers.add(container);
                    }
                } finally {
                    releasePluginOwnership(meta.id());
                }
            } catch (Throwable throwable) {
                FatalErrors.rethrowIfFatal(throwable);
                LOGGER.error("Failed to attach plugin [{}]. Skipping execution. Reason: {}",
                        meta.id(), throwable.toString(), throwable);
                recordLoadResult(PluginLoadResult.failed(meta.id(), throwable));

                if (config.strict()) {
                    throw new IllegalStateException("Plugin preparation failed: " + meta.id(), throwable);
                }
            }
        }

        long registerStart = System.nanoTime();
        List<PluginData> preparedContainers = new ArrayList<>(attachedContainers.size());
        for (PluginData container : attachedContainers) {
            String pluginId = container.metadata().id();
            try {
                acquirePluginOwnership(pluginId, false);
                try {
                    if (closed) {
                        throw new IllegalStateException("PluginManager is closed");
                    }
                    if (!attachedPlugins.containsKey(pluginId)) {
                        continue;
                    }
                    if (skipUnavailableDependencies(container.metadata(), preparedPlugins, "prepared")) {
                        continue;
                    }
                    registerMixins(container);
                    preparedPlugins.add(pluginId);
                    preparedContainers.add(container);
                } finally {
                    releasePluginOwnership(pluginId);
                }
            } catch (Throwable throwable) {
                FatalErrors.rethrowIfFatal(throwable);
                LOGGER.error(
                        "Failed to prepare plugin [{}]. Skipping execution. Reason: {}",
                        pluginId,
                        throwable.toString(),
                        throwable
                );
                recordLoadResult(PluginLoadResult.failed(pluginId, throwable));

                if (config.strict() || throwable instanceof UnsafeMixinStateException) {
                    throw new IllegalStateException("Plugin preparation failed: " + pluginId, throwable);
                }
            }
        }

        synchronized (lifecycleLock) {
            preparingBatch = false;
        }
        long startTime = System.nanoTime();
        for (PluginData container : preparedContainers) {
            String pluginId = container.metadata().id();
            try {
                acquirePluginOwnership(pluginId, false);
                try {
                    if (closed) {
                        throw new IllegalStateException("PluginManager is closed");
                    }
                    if (skipUnavailableDependencies(container.metadata(), plugins.keySet(), "loaded")) {
                        continue;
                    }
                    if (startPlugin(container) || plugins.containsKey(pluginId)) {
                        recordLoadResult(PluginLoadResult.loaded(pluginId));
                    }
                } finally {
                    releasePluginOwnership(pluginId);
                }
            } catch (Throwable throwable) {
                FatalErrors.rethrowIfFatal(throwable);
                LOGGER.error(
                        "Failed to initialize plugin [{}]. Skipping execution. Reason: {}",
                        pluginId,
                        throwable.toString(),
                        throwable
                );
                recordLoadResult(PluginLoadResult.failed(pluginId, throwable));

                if (config.strict() || !mixinsRegisteredPlugins.isEmpty()) {
                    throw new IllegalStateException("Plugin load failed: " + pluginId, throwable);
                }
            }
        }
        long endTime = System.nanoTime();

        logLoadSummary();
        LOGGER.info("Plugin manager active with {} user plugin(s) and {} core component(s).",
                plugins.size(), corePlugins.size());
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug(
                    "Plugin load phases (ms): discovery={}, parse+gate={}, resolve={}, attach={}, "
                            + "register={}, start={}",
                    TimeUnit.NANOSECONDS.toMillis(parseStart - discoveryStart),
                    TimeUnit.NANOSECONDS.toMillis(resolveStart - parseStart),
                    TimeUnit.NANOSECONDS.toMillis(attachStart - resolveStart),
                    TimeUnit.NANOSECONDS.toMillis(registerStart - attachStart),
                    TimeUnit.NANOSECONDS.toMillis(startTime - registerStart),
                    TimeUnit.NANOSECONDS.toMillis(endTime - startTime)
            );
        }
    }

    /**
     * Builds a resolution view whose already running descriptors cannot be replaced or ordered retroactively.
     *
     * @param candidates approved descriptors discovered for this batch
     * @return candidates with authoritative runtime versions and the original core descriptor instances
     * @throws IllegalStateException if strict mode finds duplicate candidates for a running plugin
     */
    private List<Metadata> runtimeCandidates(List<Metadata> candidates) {
        Map<String, PluginData> active = new HashMap<>(plugins);
        Set<String> runningIds = active.keySet();
        Set<String> seenActive = new LinkedHashSet<>();
        List<Metadata> descriptors = new ArrayList<>();
        for (Metadata candidate : candidates) {
            if (!runningIds.contains(candidate.id())) {
                descriptors.add(resolutionMetadata(candidate, runningIds, false));
            } else if (config.strict() && !seenActive.add(candidate.id())) {
                throw new IllegalStateException("Duplicate plugin identifier [%s]".formatted(candidate.id()));
            }
        }
        active.values().stream().sorted(Comparator.comparing(PluginData::id))
                .forEach(plugin -> descriptors.add(resolutionMetadata(plugin.metadata(), runningIds, true)));
        // Core identity is part of the resolver's protection against user descriptors with reserved IDs.
        descriptors.addAll(corePlugins);
        return descriptors;
    }

    /**
     * Removes ordering obligations that cannot apply to entrypoints which have already run.
     *
     * @param metadata declared descriptor whose version and compatibility declarations must remain authoritative
     * @param runningIds identifiers whose entrypoints have already completed
     * @param running whether this descriptor is already active
     * @return descriptor used only for dependency resolution, never for publishing a new plugin
     */
    private static Metadata resolutionMetadata(Metadata metadata, Set<String> runningIds, boolean running) {
        if (!running && runningIds.isEmpty()) {
            return metadata;
        }
        return new Metadata(
                metadata.schema(), metadata.name(), metadata.description(), metadata.id(), metadata.version(),
                metadata.environment(), metadata.authors(), metadata.license(), metadata.contacts(),
                running ? Map.of() : metadata.dependencies(),
                running ? List.of() : metadata.loadBefore().stream().filter(id -> !runningIds.contains(id)).toList(),
                running ? List.of() : metadata.loadAfter().stream().filter(id -> !runningIds.contains(id)).toList(),
                metadata.mainEntrypoints(), metadata.mixins(), metadata.conflicts(),
                metadata.clientEntrypoints(), metadata.serverEntrypoints(),
                metadata.clientMixins(), metadata.serverMixins()
        );
    }

    /**
     * Parses plugin manifests in parallel while preserving the original archive order.
     *
     * @param pluginArchives  discovered plugin archives
     * @param disabledPlugins normalized disabled plugin entries
     * @return parse results aligned with {@code pluginArchives}
     */
    private List<ParsedPlugin> parsePluginMetadata(
            List<PluginArchive> pluginArchives,
            Set<String> disabledPlugins
    ) {
        int threadCount = Math.min(16, Math.max(2, Runtime.getRuntime().availableProcessors()));
        List<ParsedPlugin> results = new ArrayList<>(pluginArchives.size());

        try (ExecutorService executor = Executors.newFixedThreadPool(threadCount)) {
            List<Future<ParsedPlugin>> futures = new ArrayList<>(pluginArchives.size());
            for (PluginArchive archive : pluginArchives) {
                futures.add(executor.submit(() -> parsePlugin(archive, disabledPlugins)));
            }

            for (int i = 0; i < futures.size(); i++) {
                try {
                    results.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while parsing plugin metadata", e);
                } catch (ExecutionException e) {
                    Throwable cause = (e.getCause() != null) ? e.getCause() : e;
                    FatalErrors.rethrowIfFatal(cause);
                    results.add(ParsedPlugin.failed(pluginArchives.get(i), cause));
                }
            }
        }

        return results;
    }

    /**
     * Parses a single plugin manifest or returns a skipped/failed result.
     *
     * @param archive         plugin archive with source metadata
     * @param disabledPlugins normalized disabled plugin entries
     * @return parsed plugin result
     */
    private ParsedPlugin parsePlugin(PluginArchive archive, Set<String> disabledPlugins) {
        File pluginFile = archive.file();
        String pluginFileName = pluginFile.getName();
        if (disabledPlugins.contains(pluginFileName.toLowerCase(Locale.ROOT))) {
            return ParsedPlugin.disabled(archive);
        }

        String contentHash = null;
        Throwable hashFailure = null;
        try {
            contentHash = hashArchive(pluginFile.toPath());
        } catch (Throwable failure) {
            FatalErrors.rethrowIfFatal(failure);
            hashFailure = failure;
        }

        try {
            PluginManifestParser.ParsedJarManifest manifest = manifestParser.fromJarFileWithClassEntries(
                    pluginFile.toPath(),
                    config.metadataFileName(),
                    config.pluginIconName()
            );
            return ParsedPlugin.parsed(
                    archive,
                    manifest.metadata(),
                    manifest.classEntries(),
                    manifest.multiRelease(),
                    manifest.iconPresent(),
                    contentHash,
                    hashFailure
            );
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            return ParsedPlugin.failed(archive, throwable);
        }
    }

    /**
     * Result of parsing one plugin manifest before environment and duplicate checks.
     *
     * @param archive              plugin archive with source metadata
     * @param metadata             parsed metadata, or {@code null} for skipped/failed entries
     * @param classEntries         class resource paths from the same archive
     * @param multiRelease         whether the archive is a multi-release JAR
     * @param iconPresent          whether the archive contains the configured icon
     * @param sha256               content fingerprint captured before manifest parsing, or {@code null} on failure
     * @param hashFailure          content hashing failure, or {@code null}
     * @param failure              parsing failure, or {@code null}
     * @param disabledByFileName   whether the archive name is listed in the disabled plugin file
     */
    private record ParsedPlugin(
            PluginArchive archive,
            Metadata metadata,
            List<String> classEntries,
            boolean multiRelease,
            boolean iconPresent,
            String sha256,
            Throwable hashFailure,
            Throwable failure,
            boolean disabledByFileName
    ) {

        private static ParsedPlugin disabled(PluginArchive archive) {
            return new ParsedPlugin(archive, null, List.of(), false, false, null, null, null, true);
        }

        private static ParsedPlugin parsed(
                PluginArchive archive,
                Metadata metadata,
                List<String> classEntries,
                boolean multiRelease,
                boolean iconPresent,
                String sha256,
                Throwable hashFailure
        ) {
            return new ParsedPlugin(
                    archive, metadata, classEntries, multiRelease, iconPresent, sha256, hashFailure, null, false);
        }

        private static ParsedPlugin failed(PluginArchive archive, Throwable failure) {
            return new ParsedPlugin(archive, null, List.of(), false, false, null, null, failure, false);
        }
    }

    /**
     * Candidate map populated after an archive is approved.
     * <p>
     * Keeps the original duplicate-ID and trusted-archive selection rules in one place so pending archives can be
     * appended after {@link PluginApprovalGate#flushPending()} without duplicating that logic.
     */
    private static final class CandidateSet {
        private final boolean strict;
        private final List<Metadata> candidates = new ArrayList<>();
        private final Map<String, ParsedPlugin> selected = new HashMap<>();

        /**
         * Creates a candidate set for the active load mode.
         *
         * @param strict whether duplicate identifiers must abort plugin resolution
         */
        private CandidateSet(boolean strict) {
            this.strict = strict;
        }

        /**
         * Adds an approved archive using deterministic duplicate selection rules.
         * <p>
         * Strict mode keeps both same-trust candidates so the resolver can report the duplicate. Lenient mode keeps
         * the first archive and reports the later archive as skipped by returning {@code false}.
         *
         * @param parsedPlugin parsed archive data
         * @return {@code true} when the archive was added to the candidate set
         */
        private boolean add(ParsedPlugin parsedPlugin) {
            PluginArchive archive = parsedPlugin.archive();
            Metadata metadata = parsedPlugin.metadata();
            File pluginFile = archive.file();
            String pluginId = metadata.id();
            ParsedPlugin existing = selected.get(pluginId);
            File existingFile = existing != null ? existing.archive().file() : null;
            boolean existingTrusted = existing != null && existing.archive().trusted();

            if (existingFile != null && existingTrusted != archive.trusted()) {
                if (existingTrusted) {
                    LOGGER.info(
                            "Duplicate plugin ID [{}]: replacing trusted archive [{}] with source archive [{}]",
                            pluginId,
                            existingFile,
                            pluginFile
                    );
                    candidates.removeIf(candidate -> candidate.id().equals(pluginId));
                    candidates.add(metadata);
                    selected.put(pluginId, parsedPlugin);
                    return true;
                }
                LOGGER.warn(
                        "Duplicate plugin ID [{}]: keeping source archive [{}], ignoring trusted archive [{}]",
                        pluginId,
                        existingFile,
                        pluginFile
                );
                return false;
            }

            if (existingFile != null && !strict) {
                LOGGER.warn(
                        "Duplicate plugin ID [{}]: keeping first archive [{}], ignoring [{}]",
                        pluginId,
                        existingFile,
                        pluginFile
                );
                return false;
            }

            candidates.add(metadata);
            selected.put(pluginId, parsedPlugin);
            LOGGER.debug("Candidate plugin discovered: [{}] ({}@{})", metadata.name(), pluginId, metadata.version());
            return true;
        }
    }

    /**
     * Loads an individual plugin into the flat {@link KnotClassLoader}, registers its mixins,
     * instantiates the entrypoint class, and executes {@link Plugin#onInitialize(PluginData)}.
     *
     * <p>A re-entrant call for a plugin ID whose lifecycle ownership is already held by the current thread is
     * recorded as skipped instead of starting a second instance. Calls that would close a wait-for ownership cycle
     * through other threads fail with an explanatory error instead of blocking forever.
     *
     * @param container plugin metadata and file container
     * @throws IllegalStateException if the manager is closed or not initialized, the environment is incompatible,
     *                               the container has no physical archive path, batch preparation is in progress,
     *                               or waiting for another load would form an ownership cycle
     * @throws RuntimeException      if a core ID is used, required dependencies are missing or incompatible, an archive
     *                               differs from an earlier attachment, or attachment, mixin parsing, or startup fails
     * @throws NullPointerException if {@code container} is null
     */
    @Override
    public void loadPlugin(PluginData container) {
        if (closed) {
            throw new IllegalStateException("PluginManager is closed");
        }
        if (!initialized) {
            throw new IllegalStateException("PluginManager is not initialized. Call init() first.");
        }
        Objects.requireNonNull(container, "Plugin container cannot be null");

        Metadata meta = container.metadata();
        String id = meta.id();

        if (!meta.environment().isCompatibleWith(config.environment())) {
            throw new IllegalStateException(
                    "Plugin [%s] is not compatible with environment [%s]"
                            .formatted(id, config.environment())
            );
        }

        container.getPluginFile()
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot load user plugin '" + id + "' without a physical JAR file"
                ));

        try {
            if (skipReentrantLoad(id)) {
                return;
            }
            try {
                acquirePluginOwnership(id, true);
            } catch (IllegalStateException failure) {
                recordLoadResult(PluginLoadResult.failed(id, failure));
                LOGGER.error("Failed to load plugin [{}]: {}", id, failure.toString(), failure);
                throw failure;
            }
            try {
                if (closed) {
                    throw new IllegalStateException("PluginManager is closed");
                }
                try {
                    if (Constants.LOADER_ID.equals(id) || JavaRuntimeComponent.ID.equals(id)
                            || corePlugins.stream().anyMatch(core -> core.id().equals(id))) {
                        throw new IllegalStateException("Plugin ID [" + id + "] is reserved for a core component");
                    }
                    if (plugins.containsKey(id)) {
                        verifyAttachedArchive(container);
                        LOGGER.debug("Plugin [{}] is already loaded. Skipping duplicate load request.", id);
                        return;
                    }
                    validateRuntimeDependencies(meta, true);
                    if (!preparePlugin(container) || !startPlugin(container)) {
                        return;
                    }
                    recordLoadResult(PluginLoadResult.loaded(id));
                } catch (Throwable throwable) {
                    FatalErrors.rethrowIfFatal(throwable);
                    recordLoadResult(PluginLoadResult.failed(id, throwable));
                    LOGGER.error("Failed to load plugin [{}]: {}", id, throwable.toString(), throwable);
                    throw new RuntimeException("Failed to load plugin: " + id, throwable);
                }
            } finally {
                releasePluginOwnership(id);
            }
        } finally {
            logClasspathConflictSummary();
        }
    }

    /**
     * Reports a load request that re-enters the lifecycle ownership already held by the current thread.
     *
     * @param pluginId identifier whose lifecycle ownership may already be held by the current thread
     * @return {@code true} when the request was recorded as skipped
     */
    private boolean skipReentrantLoad(String pluginId) {
        boolean ownedByCurrent;
        synchronized (lifecycleLock) {
            ownedByCurrent = pluginOwners.get(pluginId) == Thread.currentThread();
        }
        if (!ownedByCurrent) {
            return false;
        }
        recordLoadResult(PluginLoadResult.skipped(pluginId, ALREADY_LOADING_REASON));
        LOGGER.debug("Skipping re-entrant load request for plugin [{}]", pluginId);
        return true;
    }

    /**
     * Acquires exclusive lifecycle ownership for a plugin while rejecting wait-for cycles.
     * <p>
     * Normal contenders wait until the current owner releases the plugin. Only a real ownership cycle along the
     * owner-to-waiting chain of the current thread is rejected; the shared monitor is released while waiting and
     * is never held during callbacks or I/O.
     *
     * @param pluginId identifier of the plugin lifecycle to acquire
     * @param direct whether the request comes from the direct loading API
     * @throws IllegalStateException if batch preparation excludes a direct load, the current thread already
     *                               owns the plugin, waiting would close a cycle,
     *                               or the current thread is interrupted while waiting
     */
    private void acquirePluginOwnership(String pluginId, boolean direct) {
        Thread current = Thread.currentThread();
        synchronized (lifecycleLock) {
            if (direct && preparingBatch) {
                throw new IllegalStateException("Cannot load plugin [" + pluginId
                        + "] during batch preparation; retry after mixin registration");
            }
            Thread owner = pluginOwners.get(pluginId);
            if (owner == current) {
                throw new IllegalStateException(
                        "Plugin [" + pluginId + "] lifecycle is already owned by the current thread");
            }
            if (owner == null) {
                pluginOwners.put(pluginId, current);
                return;
            }
            pluginWaiting.put(current, pluginId);
            try {
                while (owner != null) {
                    rejectOwnershipCycle(pluginId, current, owner);
                    try {
                        lifecycleLock.wait();
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(
                                "Interrupted while waiting to load plugin [" + pluginId + "]", exception);
                    }
                    owner = pluginOwners.get(pluginId);
                }
                pluginOwners.put(pluginId, current);
            } finally {
                pluginWaiting.remove(current);
            }
        }
    }

    /**
     * Rejects a wait that would close an ownership cycle through other waiting load calls.
     *
     * @param pluginId requested plugin identifier
     * @param current  thread attempting to acquire ownership
     * @param owner    current owner of the requested plugin
     * @throws IllegalStateException if following owners and their waiting targets reaches the current thread
     */
    private void rejectOwnershipCycle(String pluginId, Thread current, Thread owner) {
        StringBuilder cycle = new StringBuilder(pluginId);
        Thread currentOwner = owner;
        while (currentOwner != null) {
            if (currentOwner == current) {
                cycle.append(" -> ").append(pluginId);
                throw new IllegalStateException(
                        "Deadlock detected while loading plugin [" + pluginId + "]: ownership wait cycle " + cycle);
            }
            String waitingId = pluginWaiting.get(currentOwner);
            if (waitingId == null) {
                return;
            }
            cycle.append(" -> ").append(waitingId);
            currentOwner = pluginOwners.get(waitingId);
        }
    }

    /**
     * Releases lifecycle ownership held by the current thread and wakes waiting load calls.
     *
     * @param pluginId identifier of the plugin lifecycle to release
     */
    private void releasePluginOwnership(String pluginId) {
        synchronized (lifecycleLock) {
            if (pluginOwners.get(pluginId) == Thread.currentThread()) {
                pluginOwners.remove(pluginId);
                lifecycleLock.notifyAll();
            }
        }
    }

    /**
     * Attaches a plugin archive, registers its mixins, and marks it ready for startup.
     *
     * @param container plugin metadata and file container
     * @return {@code true} if the plugin is ready for startup, {@code false} if it is already loaded
     * @throws IllegalStateException if the plugin has no physical JAR file
     * @throws MalformedURLException if the plugin archive cannot be converted to a URL
     */
    private boolean preparePlugin(PluginData container) throws MalformedURLException {
        String id = container.metadata().id();

        if (plugins.containsKey(id)) {
            return false;
        }
        if (preparedPlugins.contains(id)) {
            verifyAttachedArchive(container);
            requireActiveAttachment(id);
            return true;
        }

        if (!attachPlugin(container, null)) {
            return false;
        }
        registerMixins(container);
        preparedPlugins.add(id);
        LOGGER.debug("Prepared plugin [{}] ({})", container.metadata().name(), id);
        return true;
    }

    /**
     * Attaches a plugin archive using pre-parsed metadata when available.
     *
     * @param container plugin metadata and file container
     * @param parsed    pre-parsed archive data, or {@code null} for direct loads
     * @return {@code true} if the archive is attached, {@code false} if the plugin is already loaded
     * @throws IllegalStateException if the plugin has no physical JAR file or the archive changed
     * @throws MalformedURLException if the plugin archive cannot be converted to a URL
     */
    private boolean attachPlugin(PluginData container, ParsedPlugin parsed) throws MalformedURLException {
        Metadata meta = container.metadata();
        String id = meta.id();

        if (plugins.containsKey(id)) {
            return false;
        }
        File jarFile = container.getPluginFile()
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot load user plugin '" + id + "' without a physical JAR file"
                ));

        Path jarPath = jarFile.toPath();
        URL jarUrl = jarFile.toURI().toURL();
        validateRuntimeDependencies(meta, false);
        boolean collectEntries = parsed == null && !attachedArchives.containsKey(id);
        ArchiveInspection inspection = inspectArchive(container, parsed, collectEntries);
        AttachedArchive archive = inspection.identity();
        String expectedHash = parsed != null
                ? parsed.sha256()
                : approvedHashes.get(archiveHashKey(jarPath));
        AttachedArchive previous = attachedArchives.get(id);
        if (previous != null) {
            requireSameArchive(id, previous, archive);
            requireExpectedHash(jarFile, expectedHash, archive);
            requireActiveAttachment(id);
            return true;
        }
        requireExpectedHash(jarFile, expectedHash, archive);

        List<String> effectiveClassEntries = inspection.classEntries();
        synchronized (attachmentLock) {
            if (closed) {
                throw new IllegalStateException("PluginManager is closed");
            }
            PluginResourceCache.invalidate(jarPath);
            boolean attached = false;
            try {
                if (parsed != null) {
                    if (effectiveClassEntries.isEmpty()) {
                        classLoader.addURL(jarUrl, false);
                    } else {
                        classLoader.addURL(jarUrl, true, effectiveClassEntries, parsed.multiRelease());
                    }
                } else {
                    classLoader.addURL(jarUrl, !activeMixins(meta).isEmpty());
                }
                attached = true;
            } finally {
                // A failed indexer or arbitrary subclass may still have published its URL; preserve identity.
                if (classLoader.hasActiveURL(jarUrl)) {
                    attachedArchives.putIfAbsent(id, archive);
                    recordClasspathUsage(id, effectiveClassEntries);
                    if (attached) {
                        attachedPlugins.putIfAbsent(id, jarUrl);
                    }
                }
            }
            if (!attached || !attachedPlugins.containsKey(id)) {
                throw new IllegalStateException(
                        "Classloader did not attach plugin [" + id + "] archive [" + jarPath + "]");
            }
        }

        LOGGER.debug("Attached plugin archive [{}] ({})", meta.name(), id);
        return true;
    }

    /**
     * Verifies that a plugin previously published to the classloader still has its original URL active.
     *
     * @param id plugin identifier whose attachment must be active
     * @throws IllegalStateException if the attachment did not complete or the loader no longer has the URL active
     */
    private void requireActiveAttachment(String id) {
        URL attachedUrl = attachedPlugins.get(id);
        if (attachedUrl == null) {
            throw new IllegalStateException("Plugin [" + id
                    + "] was published to the classpath but attachment did not complete; restart required");
        }
        if (!classLoader.hasActiveURL(attachedUrl)) {
            throw new IllegalStateException("Plugin [" + id + "] archive [" + attachedUrl
                    + "] is not active in the classloader; restart required");
        }
    }

    /**
     * Verifies that an archive still matches the expected content fingerprint.
     *
     * @param jarFile      archive file used in diagnostics
     * @param expectedHash expected content fingerprint, or {@code null} when no check is required
     * @param archive      inspected archive identity carrying the current fingerprint
     * @throws IllegalStateException if the current fingerprint differs from the expected one
     */
    private static void requireExpectedHash(File jarFile, String expectedHash, AttachedArchive archive) {
        if (expectedHash == null) {
            return;
        }
        String currentHash = archive.sha256();
        if (!expectedHash.equals(currentHash)) {
            throw new IllegalStateException("JAR changed between approval and load for [" + jarFile
                    + "] — expected " + expectedHash + ", got " + currentHash);
        }
    }

    /**
     * Describes the immutable identity of an archive that cannot be replaced in the flat classpath.
     *
     * @param path real filesystem path used to compare aliases consistently
     * @param metadata declarations associated with this attachment
     * @param sha256 content fingerprint captured before registration
     */
    private record AttachedArchive(Path path, Metadata metadata, String sha256) {
    }

    /**
     * Holds inspection results without retaining diagnostic class entries in the lifetime attachment identity.
     *
     * @param identity immutable path, declarations and content fingerprint
     * @param classEntries class resources collected during validation, or empty when no scan was requested
     */
    private record ArchiveInspection(AttachedArchive identity, List<String> classEntries) {
    }

    /**
     * Validates the physical archive and captures its replacement identity.
     *
     * @param container      trusted or approved plugin whose archive must be readable
     * @param parsed         pre-parsed archive data, or {@code null} for direct loads
     * @param collectEntries whether class entries must be collected from the archive on a direct load
     * @return validated identity and any requested class resources
     * @throws IllegalStateException if the container has no physical path
     * @throws UncheckedIOException if the path is not a readable JAR
     */
    private static ArchiveInspection inspectArchive(PluginData container, ParsedPlugin parsed, boolean collectEntries) {
        Path path = container.getPluginPath().orElseThrow(() -> new IllegalStateException(
                "Cannot load user plugin '" + container.id() + "' without a physical JAR file"));
        try {
            requireReadableFile(path);
            List<String> classEntries;
            if (parsed != null) {
                classEntries = parsed.classEntries();
            } else {
                try (JarFile jar = new JarFile(path.toFile(), false)) {
                    jar.size();
                    classEntries = collectEntries
                            ? PluginManifestParser.collectClassEntries(jar)
                            : List.of();
                }
            }
            AttachedArchive identity = new AttachedArchive(path.toRealPath(), container.metadata(), sha256(path));
            return new ArchiveInspection(identity, classEntries);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "Cannot read plugin [" + container.id() + "] archive [" + path + "]", exception);
        }
    }

    /**
     * Checks that an archive path points to a readable regular file.
     *
     * @param path archive path to validate
     * @throws IOException if the path is not a readable regular file
     */
    private static void requireReadableFile(Path path) throws IOException {
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IOException("Not a readable regular JAR file: " + path);
        }
    }

    /**
     * Validates an archive as a readable regular file and computes its content fingerprint.
     *
     * @param file archive path
     * @return lowercase hexadecimal SHA-256
     * @throws IOException if the path is not a readable regular file or cannot be read
     */
    private static String hashArchive(Path file) throws IOException {
        requireReadableFile(file);
        return sha256(file);
    }

    /**
     * Rejects attempts to reuse a plugin ID with an archive different from its irreversible attachment.
     *
     * @param container descriptor supplied for a duplicate or retry request
     * @throws IllegalStateException if declarations or archive identity differ
     * @throws UncheckedIOException if an attached archive can no longer be inspected
     */
    private void verifyAttachedArchive(PluginData container) {
        AttachedArchive previous = attachedArchives.get(container.id());
        if (previous != null) {
            requireSameArchive(container.id(), previous, inspectArchive(container, null, false).identity());
        }
    }

    private static void requireSameArchive(String id, AttachedArchive previous, AttachedArchive current) {
        if (!previous.equals(current)) {
            throw new IllegalStateException("Plugin [" + id + "] is already attached from [" + previous.path()
                    + "] with different archive content or metadata; restart with a new classloader to replace it");
        }
    }

    /**
     * Records which plugins provide each attachable class resource and flags cross-plugin overlaps.
     *
     * @param pluginId     identifier of the plugin whose archive was attached
     * @param classEntries class resource paths provided by the archive
     */
    private void recordClasspathUsage(String pluginId, List<String> classEntries) {
        for (String classEntry : classEntries) {
            String binaryName = conflictCandidateClassName(classEntry);
            if (binaryName == null || classLoader.delegatesToParent(binaryName)) {
                continue;
            }

            ClasspathResourceUsage usage = classpathResourceUsage.computeIfAbsent(
                    classEntry,
                    path -> new ClasspathResourceUsage(path, pluginId)
            );
            if (usage.register(pluginId) && usage.isConflict()) {
                reportedConflictResources.add(classEntry);
                classpathConflictLogPending.set(true);
            }
        }
    }

    /**
     * Converts a class resource path into a binary class name eligible for conflict detection.
     *
     * @param classEntry archive entry name
     * @return binary class name, or {@code null} when the entry is not an attachable application class
     */
    private static String conflictCandidateClassName(String classEntry) {
        if (classEntry == null || !classEntry.endsWith(".class")) {
            return null;
        }
        if ("module-info.class".equals(classEntry) || classEntry.startsWith("META-INF/")) {
            return null;
        }

        String binaryName = classEntry.substring(0, classEntry.length() - ".class".length()).replace('/', '.');
        return binaryName.isEmpty() ? null : binaryName;
    }

    /**
     * Clears the current report without forgetting providers that remain attached to the classpath.
     */
    private void resetClasspathConflicts() {
        synchronized (attachmentLock) {
            reportedConflictResources.clear();
            classpathConflictLogPending.set(false);
        }
    }

    /**
     * Logs a bounded warning summary when new classpath conflicts were recorded since the last report.
     */
    private void logClasspathConflictSummary() {
        if (!classpathConflictLogPending.compareAndSet(true, false)) {
            return;
        }

        List<ClasspathConflict> conflicts = getClasspathConflicts();
        if (conflicts.isEmpty()) {
            return;
        }

        int shown = Math.min(conflicts.size(), MAX_CLASSPATH_CONFLICT_WARNINGS);
        StringBuilder message = new StringBuilder(
                "Classpath conflicts detected in %d resource(s); first-wins order keeps the earliest archive:"
                        .formatted(conflicts.size())
        );
        for (int index = 0; index < shown; index++) {
            ClasspathConflict conflict = conflicts.get(index);
            message.append(System.lineSeparator())
                    .append("  ")
                    .append(conflict.resourcePath())
                    .append(" -> winner [")
                    .append(conflict.winnerPluginId())
                    .append("], also provided by ")
                    .append(conflict.pluginIds().stream()
                            .filter(id -> !id.equals(conflict.winnerPluginId()))
                            .toList());
        }
        if (conflicts.size() > shown) {
            message.append(System.lineSeparator())
                    .append("  ... and ")
                    .append(conflicts.size() - shown)
                    .append(" more conflict(s)");
        }
        LOGGER.warn(message.toString());
    }

    /**
     * Returns an immutable snapshot of cross-plugin classpath conflicts sorted by resource path.
     *
     * @return immutable conflict list
     */
    @Override
    public List<ClasspathConflict> getClasspathConflicts() {
        synchronized (attachmentLock) {
            return classpathResourceUsage.values().stream()
                    .filter(usage -> reportedConflictResources.contains(usage.resourcePath))
                    .map(ClasspathResourceUsage::toConflict)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(ClasspathConflict::resourcePath))
                    .toList();
        }
    }

    /**
     * Tracks plugins that provide one class resource while preserving discovery order.
     * <p>
     * All access occurs under {@code attachmentLock}, so the conflicting provider set is allocated lazily only when
     * a second distinct plugin is registered.
     */
    private static final class ClasspathResourceUsage {

        private final String resourcePath;
        private final String winnerPluginId;
        private Set<String> conflictingPluginIds;

        private ClasspathResourceUsage(String resourcePath, String winnerPluginId) {
            this.resourcePath = resourcePath;
            this.winnerPluginId = winnerPluginId;
        }

        /**
         * Registers a providing plugin.
         *
         * @param pluginId plugin identifier
         * @return {@code true} when this plugin was not recorded before
         */
        private boolean register(String pluginId) {
            if (pluginId.equals(winnerPluginId)) {
                return false;
            }
            if (conflictingPluginIds == null) {
                conflictingPluginIds = new LinkedHashSet<>();
                conflictingPluginIds.add(winnerPluginId);
            }
            return conflictingPluginIds.add(pluginId);
        }

        /**
         * Checks whether the resource is provided by more than one plugin.
         *
         * @return {@code true} when at least two distinct plugins provide the resource
         */
        private boolean isConflict() {
            return conflictingPluginIds != null;
        }

        /**
         * Builds an immutable conflict snapshot.
         *
         * @return conflict record, or {@code null} when only one plugin provides the resource
         */
        private ClasspathConflict toConflict() {
            if (conflictingPluginIds == null) {
                return null;
            }
            return new ClasspathConflict(resourcePath, List.copyOf(conflictingPluginIds), winnerPluginId);
        }
    }

    /**
     * Registers all declared mixins that apply to the active environment for an attached plugin.
     *
     * <p>The plugin's canonical manifest ID is passed as the mixin owner so Mixin diagnostics identify the plugin
     * instead of reporting an unknown owner. Wrong-side declarations are neither validated nor registered.
     *
     * @param container plugin metadata and file container
     */
    private void registerMixins(PluginData container) {
        Metadata meta = container.metadata();
        String id = meta.id();

        if (mixinsRegisteredPlugins.contains(id)) {
            return;
        }
        if (failedMixinPlugins.contains(id)) {
            throw new UnsafeMixinStateException(
                    "Mixin registration may have left partial state for plugin " + id + "; restart required");
        }

        List<String> mixins = activeMixins(meta);
        if (mixins.isEmpty()) {
            return;
        }

        mixinRegistrar.validateMixins(mixins);
        try {
            for (String mixin : mixins) {
                mixinRegistrar.addMixin(mixin, id);
            }
        } catch (Throwable failure) {
            FatalErrors.rethrowIfFatal(failure);
            failedMixinPlugins.add(id);
            throw new UnsafeMixinStateException("Mixin registration may have left partial state for plugin " + id,
                    failure);
        }
        mixinsRegisteredPlugins.add(id);
        LOGGER.debug("Registered {} mixin configuration(s) for plugin [{}]", mixins.size(), id);
    }

    /**
     * Starts a prepared plugin by creating each active entrypoint and invoking
     * {@link Plugin#onInitialize(PluginData)} in declaration order.
     *
     * <p>Main entrypoints run first, followed by the active client or server list. If any entrypoint fails, every
     * handler constructed for this plugin is shut down in reverse creation order before the failure is rethrown.
     *
     * @param container plugin metadata and file container
     * @return {@code true} if the plugin was started, {@code false} if it was already loaded or closed during startup
     * @throws IllegalStateException  if the plugin was not prepared or cannot be started
     * @throws ReflectiveOperationException if an entrypoint cannot be loaded or instantiated
     */
    private boolean startPlugin(PluginData container) throws ReflectiveOperationException {
        Metadata meta = container.metadata();
        String id = meta.id();

        if (!preparedPlugins.contains(id)) {
            throw new IllegalStateException("Plugin was not prepared: " + id);
        }
        validateRuntimeDependencies(meta, true);

        File jarFile = container.getPluginFile()
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot load user plugin '" + id + "' without a physical JAR file"
                ));

        synchronized (stateLock) {
            if (closed || plugins.containsKey(id)) {
                return false;
            }
        }

        long startTime = System.nanoTime();

        URI iconUri = container.iconURI();
        if (iconUri == null && !iconlessPlugins.contains(id)) {
            iconUri = buildIconUri(jarFile);
            if (iconUri == null) {
                iconlessPlugins.add(id);
            }
        }

        List<String> entrypoints = activeEntrypoints(meta);
        List<Plugin> instances = new ArrayList<>(entrypoints.size());
        Path dataDirectory = pluginDataDirectory(id);
        PluginData callbackContainer = null;
        try {
            for (String entrypoint : entrypoints) {
                if (entrypoint == null || entrypoint.isBlank()) {
                    continue;
                }

                Class<?> pluginClass = Class.forName(entrypoint, false, classLoader);
                if (!Plugin.class.isAssignableFrom(pluginClass)) {
                    throw new IllegalArgumentException(
                            "Declared entrypoint [" + entrypoint + "] does not implement Plugin interface"
                    );
                }

                Plugin instance = (Plugin) pluginClass.getDeclaredConstructor().newInstance();
                instances.add(instance);
                callbackContainer = new PluginData(
                        jarFile.toPath(),
                        iconUri,
                        instances.getFirst(),
                        instances,
                        meta,
                        dataDirectory
                );
                instance.onInitialize(callbackContainer);
                LOGGER.debug("Initialized entrypoint [{}] for plugin [{}]", entrypoint, id);
            }
        } catch (Throwable failure) {
            FatalErrors.rethrowIfFatal(failure);
            shutdownInstances(id, instances);
            throw failure;
        }

        PluginData finalizedContainer = (callbackContainer != null)
                ? callbackContainer
                : new PluginData(jarFile.toPath(), iconUri, null, List.of(), meta, dataDirectory);
        boolean closedDuringStart;
        synchronized (stateLock) {
            closedDuringStart = closed;
            if (!closedDuringStart) {
                plugins.put(id, finalizedContainer);
                loadedPluginOrder.add(id);
                cachedPlugins = Map.of();
            }
        }

        if (closedDuringStart) {
            shutdownInstances(id, instances);
            return false;
        }

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
        String pluginType = instances.isEmpty() ? "library" : "plugin";
        LOGGER.info("Loaded {} [{}] ({}@{}) in {}ms", pluginType, meta.name(), id, meta.version(), elapsedMillis);
        return true;
    }

    /**
     * Returns the mixin declarations that apply to the active runtime environment.
     *
     * @param metadata plugin metadata
     * @return ordered active mixin class names
     */
    private List<String> activeMixins(Metadata metadata) {
        return metadata.mixinsFor(config.environment());
    }

    /**
     * Returns the entrypoint declarations that apply to the active runtime environment.
     *
     * @param metadata plugin metadata
     * @return ordered active entrypoint class names
     */
    private List<String> activeEntrypoints(Metadata metadata) {
        return metadata.entrypointsFor(config.environment());
    }

    /**
     * Shuts down handler instances in reverse startup order without allowing a failure to escape.
     *
     * @param pluginId  plugin identifier used for logging
     * @param instances initialized handler instances in startup order
     */
    private static void shutdownInstances(String pluginId, List<Plugin> instances) {
        for (int i = instances.size() - 1; i >= 0; i--) {
            shutdownQuietly(pluginId, instances.get(i));
        }
    }

    private List<String> unavailableDependencies(Metadata metadata, Set<String> available) {
        return metadata.dependencies().keySet().stream()
                .filter(id -> !available.contains(id))
                .filter(id -> corePlugins.stream().noneMatch(core -> core.id().equals(id)))
                .sorted()
                .toList();
    }

    /**
     * Rejects dependencies incompatible with the versions actually running, optionally requiring all to be loaded.
     *
     * @param metadata declarations of the plugin about to attach or start
     * @param requireLoaded whether missing runtime dependencies must fail rather than await another batch candidate
     * @throws IllegalStateException if a dependency is missing, self-referential, or version-incompatible
     */
    private void validateRuntimeDependencies(Metadata metadata, boolean requireLoaded) {
        Map<String, String> dependencies = metadata.dependencies();
        if (dependencies.isEmpty()) {
            return;
        }
        if (requireLoaded) {
            List<String> unavailable = unavailableDependencies(metadata, plugins.keySet());
            if (!unavailable.isEmpty()) {
                throw new IllegalStateException(
                        "Required dependencies are not loaded: " + String.join(", ", unavailable));
            }
        }
        for (Map.Entry<String, String> dependency : dependencies.entrySet()) {
            String id = dependency.getKey();
            if (metadata.id().equals(id)) {
                throw new IllegalStateException("Plugin [" + id + "] cannot depend on itself");
            }
            PluginData active = plugins.get(id);
            Metadata actual = active != null ? active.metadata() : corePlugins.stream()
                    .filter(core -> core.id().equals(id)).findFirst().orElse(null);
            if (actual == null) {
                if (requireLoaded) {
                    throw new IllegalStateException("Required dependencies are not loaded: " + id);
                }
                continue;
            }
            if (!Version.parse(actual.version()).satisfies(dependency.getValue())) {
                throw new IllegalStateException("Plugin [" + metadata.id() + "] requires [" + id + "] matching ["
                        + dependency.getValue() + "], but loaded version is [" + actual.version() + "]");
            }
        }
    }

    private boolean skipUnavailableDependencies(Metadata metadata, Set<String> available, String phase) {
        List<String> unavailable = unavailableDependencies(metadata, available);
        if (unavailable.isEmpty()) {
            return false;
        }
        String reason = "Required dependencies are not " + phase + ": " + String.join(", ", unavailable);
        recordLoadResult(PluginLoadResult.skipped(metadata.id(), reason));
        LOGGER.warn("Skipping plugin [{}]: {}", metadata.id(), reason);
        return true;
    }

    /**
     * Shuts down a plugin instance without allowing its failure to escape.
     *
     * @param pluginId plugin identifier used for logging
     * @param instance plugin instance, may be {@code null}
     */
    private static void shutdownQuietly(String pluginId, Plugin instance) {
        if (instance == null) {
            return;
        }
        try {
            instance.onShutdown();
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Failed to shut down plugin [{}]. Reason: {}", pluginId, throwable.toString(), throwable);
        }
    }

    /**
     * Shuts down loaded plugins in reverse load order and clears plugin manager state.
     */
    @Override
    public void close() {
        List<String> pluginOrder;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            pluginOrder = List.copyOf(loadedPluginOrder);
        }

        for (int i = pluginOrder.size() - 1; i >= 0; i--) {
            String pluginId = pluginOrder.get(i);
            PluginData pluginData = plugins.get(pluginId);
            if (pluginData == null) {
                continue;
            }
            shutdownInstances(pluginId, pluginData.instances());
        }

        synchronized (attachmentLock) {
            attachedPlugins.clear();
            attachedArchives.clear();
            classpathResourceUsage.clear();
            resetClasspathConflicts();
        }
        synchronized (stateLock) {
            plugins.clear();
            corePlugins.clear();
            approvedHashes.clear();
            mixinsRegisteredPlugins.clear();
            iconlessPlugins.clear();
            preparedPlugins.clear();
            failedMixinPlugins.clear();
            loadedPluginOrder.clear();
            cachedPlugins = Map.of();
        }
        synchronized (lifecycleLock) {
            pluginOwners.clear();
            pluginWaiting.clear();
            lifecycleLock.notifyAll();
        }

        LOGGER.info("Plugin manager closed.");
    }

    /**
     * Returns an unmodifiable map containing all loaded user and core plugins.
     *
     * @return unmodifiable map of plugin IDs to their active containers
     */
    @Override
    public Map<String, PluginData> getPlugins() {
        synchronized (stateLock) {
            Map<String, PluginData> cache = cachedPlugins;
            if (cache.isEmpty()) {
                Map<String, PluginData> merged = new HashMap<>(plugins);
                for (Metadata coreMeta : corePlugins) {
                    merged.putIfAbsent(coreMeta.id(), new PluginData(coreMeta));
                }
                cache = Collections.unmodifiableMap(merged);
                cachedPlugins = cache;
            }
            return cache;
        }
    }

    private static final class UnsafeMixinStateException extends IllegalStateException {

        private UnsafeMixinStateException(String message) {
            super(message);
        }

        private UnsafeMixinStateException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Returns an immutable point-in-time snapshot of the current load report.
     *
     * @return load outcomes in their publication order
     */
    @Override
    public List<PluginLoadResult> getLoadResults() {
        synchronized (loadResultsLock) {
            return List.copyOf(loadResults);
        }
    }

    /**
     * Appends an outcome without copying earlier results or holding the report lock across plugin callbacks.
     *
     * @param result completed load or filtering outcome to publish in append order
     */
    private void recordLoadResult(PluginLoadResult result) {
        synchronized (loadResultsLock) {
            loadResults.add(result);
        }
    }

    /**
     * Computes the execution order of candidate plugins using topological sorting.
     *
     * @param candidates list of candidate metadata descriptors
     * @return ordered list of user plugin metadata ready for sequential initialization
     * @throws IllegalStateException if missing dependencies, constraint violations, or cycles occur
     */
    @Override
    public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
        return new DependencyResolver(corePlugins, config.strict()).resolve(candidates);
    }

    /**
     * Checks whether a plugin is excluded by the disabled plugin list.
     *
     * @param disabledPlugins normalized disabled entries
     * @param metadata        parsed plugin metadata
     * @param pluginFile      plugin archive
     * @return {@code true} if the plugin ID or archive name is disabled
     */
    private static boolean isPluginDisabled(Set<String> disabledPlugins, Metadata metadata, File pluginFile) {
        return disabledPlugins.contains(metadata.id().toLowerCase(Locale.ROOT))
                || disabledPlugins.contains(pluginFile.getName().toLowerCase(Locale.ROOT));
    }

    /**
     * Logs a concise summary of the most recent plugin load attempt.
     */
    private void logLoadSummary() {
        List<PluginLoadResult> results = getLoadResults();
        long loaded = results.stream()
                .filter(result -> result.status() == PluginLoadStatus.LOADED)
                .count();
        long failed = results.stream()
                .filter(result -> result.status() == PluginLoadStatus.FAILED)
                .count();
        long skipped = results.stream()
                .filter(result -> result.status() == PluginLoadStatus.SKIPPED)
                .count();

        LOGGER.info("Plugin load report: {} loaded, {} failed, {} skipped", loaded, failed, skipped);

        for (PluginLoadResult result : results) {
            if (result.status() == PluginLoadStatus.FAILED) {
                LOGGER.warn("Plugin [{}] failed: {}", result.pluginId(), result.message());
            }
        }
    }

    /**
     * Computes the SHA-256 fingerprint of an archive.
     *
     * @param file archive path
     * @return lowercase hexadecimal SHA-256
     * @throws IOException if the archive cannot be read
     */
    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }

        byte[] buffer = new byte[8192];
        try (InputStream input = Files.newInputStream(file)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Normalizes an archive path for use as an integrity-check key.
     *
     * @param file archive path
     * @return absolute normalized path
     */
    private static Path archiveHashKey(Path file) {
        return file.toAbsolutePath().normalize();
    }

    /**
     * Returns the per-plugin data directory inside the configured plugins directory.
     * <p>
     * Ordinary identifiers retain their legacy paths. Filesystem-conflicting identifiers use an isolated namespace;
     * existing legacy paths are reported but never migrated. No directories are created here.
     *
     * @param pluginId canonical plugin identifier
     * @return absolute normalized directory path reserved for the plugin
     */
    private Path pluginDataDirectory(String pluginId) {
        Path legacy = config.pluginsDirectory().toAbsolutePath().normalize().resolve(pluginId);
        Path directory = PluginDataDirectories.resolve(config.pluginsDirectory(), pluginId, config.pluginExtension());
        if (!directory.equals(legacy) && Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warn(
                    "Plugin [{}] uses isolated data directory [{}] because its ID conflicts with filesystem names. "
                            + "Legacy path [{}] already exists; review old data manually. "
                            + "No data is migrated automatically.",
                    pluginId, directory, legacy
            );
        }
        return directory;
    }

    /**
     * Constructs the URI pointing to an embedded icon resource within a plugin JAR.
     *
     * @param file the plugin physical file
     * @return icon URI, or {@code null} if file is null or URI creation fails
     */
    private URI buildIconUri(File file) {
        if (file == null) {
            return null;
        }

        try {
            if (!PluginResourceCache.containsEntry(file.toPath(), config.pluginIconName())) {
                return null;
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to inspect plugin icon in [{}]", file.getName(), e);
            return null;
        }

        return buildIconUri(file, true);
    }

    /**
     * Builds an icon URI when the caller already knows whether the archive contains the icon.
     *
     * @param file        plugin archive
     * @param iconPresent whether the archive contains the configured icon
     * @return icon URI, or {@code null} when the icon is absent or the URI cannot be built
     */
    private URI buildIconUri(File file, boolean iconPresent) {
        if (file == null || !iconPresent) {
            return null;
        }

        try {
            return PluginData.jarResourceURI(file.toPath(), config.pluginIconName());
        } catch (URISyntaxException _) {
            return null;
        }
    }

}
