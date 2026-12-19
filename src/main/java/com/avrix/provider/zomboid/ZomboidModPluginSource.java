package com.avrix.provider.zomboid;

import com.avrix.api.PluginArchive;
import com.avrix.api.PluginSource;
import com.avrix.core.Environment;
import com.avrix.utils.DisplayText;
import com.github.zafarkhaja.semver.Version;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discovers plugin archives declared by active Project Zomboid mods through the {@code jarPlugins} manifest key.
 * <p>
 * The scanner reads the active mod list from the client {@code default.txt} file or the dedicated-server
 * {@code Server/<name>.ini} file, then inspects only matching mod directories. It never scans arbitrary JAR files.
 */
public final class ZomboidModPluginSource implements PluginSource {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidModPluginSource.class);

    private static final String ZOMBOID_FOLDER = "Zomboid";
    private static final String MODS_FOLDER = "mods";
    private static final String SERVER_FOLDER = "Server";
    private static final String COMMON_DIRECTORY = "common";
    private static final String VERSION_DIRECTORY_PATTERN = "42*";
    private static final Pattern WORKSHOP_ITEM_PATTERN =
            Pattern.compile("/content/" + ZomboidConstants.WORKSHOP_APP_ID + "/(\\d+)/");
    private static final Pattern WINDOWS_DRIVE_PATH_PATTERN = Pattern.compile("^[A-Za-z]:");
    private static final int PARALLEL_SCAN_THRESHOLD = 16;
    private static final int MAX_SCAN_THREADS = 8;

    private final Path gameRoot;
    private final Path cacheRoot;
    private final Environment environment;
    private final String serverName;
    private final Version gameVersion;
    private final boolean strict;

    /**
     * Creates a scanner using the current user home.
     *
     * @param gameRoot    Project Zomboid installation root
     * @param environment active runtime environment
     * @param serverName  dedicated-server name, or {@code null} to use the default
     * @throws NullPointerException if {@code gameRoot} is null
     */
    public ZomboidModPluginSource(Path gameRoot, Environment environment, String serverName) {
        this(gameRoot, Path.of(System.getProperty("user.home", ".")), environment, serverName, null, false);
    }

    /**
     * Creates a scanner with an explicit user home, primarily for tests.
     *
     * @param gameRoot    Project Zomboid installation root
     * @param userHome    user home directory containing the {@code Zomboid} folder
     * @param environment active runtime environment
     * @param serverName  dedicated-server name, or {@code null} to use the default
     * @throws NullPointerException if {@code gameRoot} or {@code userHome} is null
     */
    public ZomboidModPluginSource(Path gameRoot, Path userHome, Environment environment, String serverName) {
        this(gameRoot, userHome, environment, serverName, null, false);
    }

    /**
     * Creates a scanner using the current user home.
     *
     * @param gameRoot    Project Zomboid installation root
     * @param environment active runtime environment
     * @param serverName  dedicated-server name, or {@code null} to use the default
     * @param gameVersion normalized game version, or {@code null} when unknown
     * @param strict      whether discovery errors should abort startup
     * @throws NullPointerException if {@code gameRoot} is null
     */
    public ZomboidModPluginSource(
            Path gameRoot,
            Environment environment,
            String serverName,
            String gameVersion,
            boolean strict
    ) {
        this(gameRoot, Path.of(System.getProperty("user.home", ".")), environment, serverName, gameVersion, strict);
    }

    /**
     * Creates a scanner with an explicit user home, primarily for tests.
     *
     * @param gameRoot    Project Zomboid installation root
     * @param userHome    user home directory containing the {@code Zomboid} folder
     * @param environment active runtime environment
     * @param serverName  dedicated-server name, or {@code null} to use the default
     * @param gameVersion normalized game version, or {@code null} when unknown
     * @param strict      whether discovery errors should abort startup
     * @throws NullPointerException if {@code gameRoot} or {@code userHome} is null
     */
    public ZomboidModPluginSource(
            Path gameRoot,
            Path userHome,
            Environment environment,
            String serverName,
            String gameVersion,
            boolean strict
    ) {
        this(gameRoot, environment, serverName, gameVersion, strict,
                Objects.requireNonNull(userHome, "User home cannot be null").resolve(ZOMBOID_FOLDER));
    }

    /**
     * Creates a scanner rooted in the game's resolved cache directory.
     *
     * @param gameRoot game installation root
     * @param cacheRoot directory containing {@code mods} and {@code Server}, including any cache override
     * @param environment active runtime environment
     * @param serverName server profile name, or {@code null} for the default
     * @param gameVersion normalized game version, or {@code null} when unknown
     * @param strict whether discovery errors should abort startup
     * @return scanner using the specified cache root without appending a folder name
     * @throws NullPointerException if either root is null
     */
    public static ZomboidModPluginSource forCacheRoot(
            Path gameRoot,
            Path cacheRoot,
            Environment environment,
            String serverName,
            String gameVersion,
            boolean strict
    ) {
        return new ZomboidModPluginSource(gameRoot, environment, serverName, gameVersion, strict, cacheRoot);
    }

    private ZomboidModPluginSource(
            Path gameRoot,
            Environment environment,
            String serverName,
            String gameVersion,
            boolean strict,
            Path cacheRoot
    ) {
        this.gameRoot = Objects.requireNonNull(gameRoot, "Game root cannot be null")
                .toAbsolutePath()
                .normalize();
        this.cacheRoot = Objects.requireNonNull(cacheRoot, "Cache root cannot be null")
                .toAbsolutePath()
                .normalize();
        this.environment = environment == null ? Environment.CLIENT : environment;
        this.serverName = (serverName == null || serverName.isBlank())
                ? ZomboidConstants.DEFAULT_SERVER_NAME
                : serverName.trim();
        this.gameVersion = parseVersion(gameVersion);
        this.strict = strict;
    }

    /**
     * Scans active mod directories for {@code jarPlugins} entries.
     *
     * @return normalized paths to discovered plugin archives
     * @throws IllegalStateException when strict mode is enabled and discovery errors were collected,
     *                               or when parallel mod probing is interrupted
     */
    public List<Path> scan() {
        return scanArchives().stream()
                .map(archive -> archive.file().toPath())
                .toList();
    }

    /**
     * Scans active mod directories for {@code jarPlugins} entries with source metadata.
     *
     * @return discovered plugin archives
     * @throws IllegalStateException when strict mode is enabled and discovery errors were collected,
     *                               or when parallel mod probing is interrupted
     */
    @Override
    public List<PluginArchive> scanArchives() {
        Set<String> errors = new LinkedHashSet<>();
        ActiveMods activeMods = readActiveMods(errors);
        checkDiscoveryErrors(errors);
        if (activeMods.modIds().isEmpty()) {
            LOGGER.debug("No active Project Zomboid mods found. Skipping mod.info plugin discovery.");
            return List.of();
        }

        List<ScanStep> steps = new ArrayList<>();
        collectSteamWorkshop(steps);
        collectLocalMods(steps);

        Map<Path, PluginArchive> archives = new LinkedHashMap<>();
        int totalModDirectories = countModDirectories(steps);
        int parallelThreads = Math.min(MAX_SCAN_THREADS, Runtime.getRuntime().availableProcessors());
        List<ModProbe> probes;
        if (totalModDirectories >= PARALLEL_SCAN_THRESHOLD && parallelThreads > 1) {
            probes = probeModsInParallel(steps, activeMods.modIds(), parallelThreads);
        } else {
            probes = new ArrayList<>(totalModDirectories);
            for (ScanStep step : steps) {
                for (Path modDirectory : step.modDirectories()) {
                    probes.add(probeMod(modDirectory, activeMods.modIds()));
                }
            }
        }

        filterDuplicateCopies(probes, activeMods.workshopItems(), errors);

        Iterator<ModProbe> preparedProbes = probes.iterator();
        for (ScanStep step : steps) {
            for (int index = 0; index < step.modDirectories().size(); index++) {
                activateMod(preparedProbes.next(), archives, errors);
            }
            applyFailure(step.failure(), errors);
        }

        checkDiscoveryErrors(errors);

        if (!archives.isEmpty()) {
            LOGGER.debug(
                    "Discovered {} plugin archive(s) from {} active mod(s).",
                    archives.size(),
                    activeMods.modIds().size()
            );
        }
        return List.copyOf(archives.values());
    }

    private static int countModDirectories(List<ScanStep> steps) {
        int count = 0;
        for (ScanStep step : steps) {
            count += step.modDirectories().size();
        }
        return count;
    }

    private void checkDiscoveryErrors(Set<String> errors) {
        if (strict && !errors.isEmpty()) {
            throw new IllegalStateException("Failed to discover Avrix plugins:\n - " + String.join("\n - ", errors));
        }
    }

    private ActiveMods readActiveMods(Set<String> errors) {
        if (environment == Environment.SERVER) {
            Path serverConfig = cacheRoot
                    .resolve(SERVER_FOLDER)
                    .resolve(serverName + ".ini");
            return ModConfigurationReader.readServerActiveMods(serverConfig, errors);
        }

        Path clientConfig = cacheRoot
                .resolve(MODS_FOLDER)
                .resolve(ZomboidConstants.ACTIVE_MODS_FILE_NAME);
        Set<String> activeMods = ModConfigurationReader.readClientActiveMods(clientConfig, errors);
        return new ActiveMods(activeMods, Set.of());
    }

    private void collectSteamWorkshop(List<ScanStep> steps) {
        Set<Path> steamAppsRoots = new LinkedHashSet<>();
        // SteamCMD servers also keep Workshop content below the installation, not just in an ancestor library.
        steamAppsRoots.add(gameRoot.resolve("steamapps"));
        Path ancestor = findSteamApps();
        if (ancestor != null) {
            steamAppsRoots.add(ancestor);
        }

        for (Path steamApps : steamAppsRoots) {
            Path workshopContent = steamApps.resolve("workshop").resolve("content")
                    .resolve(ZomboidConstants.WORKSHOP_APP_ID);
            if (!Files.isDirectory(workshopContent)) {
                continue;
            }

            try (DirectoryStream<Path> items = Files.newDirectoryStream(workshopContent)) {
                for (Path item : items) {
                    if (!Files.isDirectory(item)) {
                        continue;
                    }

                    Path modsRoot = item.resolve(MODS_FOLDER);
                    if (Files.isDirectory(modsRoot)) {
                        collectModDirectories(modsRoot, steps);
                    }
                }
            } catch (IOException e) {
                handleWorkshopFailure(workshopContent, e, steps);
            } catch (DirectoryIteratorException e) {
                handleWorkshopFailure(workshopContent, e.getCause(), steps);
            }
        }
    }

    private static void handleWorkshopFailure(Path workshopContent, IOException failure, List<ScanStep> steps) {
        if (failure instanceof NoSuchFileException) {
            LOGGER.debug("Workshop content disappeared before it could be scanned [{}]", workshopContent, failure);
            return;
        }
        String message = "Failed to scan Workshop content [" + workshopContent + "]: " + failure.getMessage();
        steps.add(new ScanStep(List.of(), new ScanFailure(message, failure)));
    }

    private void collectLocalMods(List<ScanStep> steps) {
        collectModDirectories(cacheRoot.resolve(MODS_FOLDER), steps);
    }

    private static void collectModDirectories(Path modsRoot, List<ScanStep> steps) {
        if (!Files.isDirectory(modsRoot)) {
            return;
        }

        List<Path> modDirectories = new ArrayList<>();
        ScanFailure failure = null;
        try (DirectoryStream<Path> mods = Files.newDirectoryStream(modsRoot)) {
            for (Path modDirectory : mods) {
                if (Files.isDirectory(modDirectory)) {
                    modDirectories.add(modDirectory);
                }
            }
        } catch (IOException e) {
            if (e instanceof NoSuchFileException) {
                LOGGER.debug("Mod directory disappeared before it could be scanned [{}]", modsRoot, e);
            } else {
                String message = "Failed to scan mod directory [" + modsRoot + "]: " + e.getMessage();
                failure = new ScanFailure(message, e);
            }
        } catch (DirectoryIteratorException e) {
            IOException cause = e.getCause();
            if (cause instanceof NoSuchFileException) {
                LOGGER.debug("Mod directory disappeared while it was being scanned [{}]", modsRoot, cause);
            } else {
                String message = "Failed to scan mod directory [" + modsRoot + "]: " + cause.getMessage();
                failure = new ScanFailure(message, cause);
            }
        }
        if (!modDirectories.isEmpty() || failure != null) {
            steps.add(new ScanStep(List.copyOf(modDirectories), failure));
        }
    }

    private List<ModProbe> probeModsInParallel(
            List<ScanStep> steps,
            Set<String> activeMods,
            int threads
    ) {
        ExecutorService executor = Executors.newFixedThreadPool(
                threads,
                Thread.ofPlatform().daemon().name("avrix-mod-probe-", 0).factory()
        );
        List<Callable<ModProbe>> tasks = new ArrayList<>();
        for (ScanStep step : steps) {
            for (Path modDirectory : step.modDirectories()) {
                tasks.add(() -> probeMod(modDirectory, activeMods));
            }
        }

        List<ModProbe> probes = new ArrayList<>(tasks.size());
        try {
            List<Future<ModProbe>> futures = executor.invokeAll(tasks);
            for (Future<ModProbe> future : futures) {
                try {
                    probes.add(future.get());
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    if (cause instanceof Error error) {
                        throw error;
                    }
                    throw new IllegalStateException("Failed to inspect mod directory", cause);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while scanning mod directories", e);
        } finally {
            executor.shutdownNow();
        }
        return probes;
    }

    private void filterDuplicateCopies(
            List<ModProbe> probes,
            Set<String> workshopItems,
            Set<String> errors
    ) {
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int index = 0; index < probes.size(); index++) {
            ModProbe probe = probes.get(index);
            if (probe != null && (probe.selectedInfo() != null || probe.commonInfo() != null)) {
                groups.computeIfAbsent(probe.modId().toLowerCase(Locale.ROOT), key -> new ArrayList<>())
                        .add(index);
            }
        }

        for (List<Integer> group : groups.values()) {
            if (group.size() <= 1) {
                continue;
            }
            String modId = probes.get(group.get(0)).modId();
            List<Integer> workshopIndices = new ArrayList<>();
            Set<String> workshopItemIds = new LinkedHashSet<>();
            for (int index : group) {
                String itemId = workshopItemId(probes.get(index).modDirectory());
                if (itemId != null) {
                    workshopIndices.add(index);
                    workshopItemIds.add(itemId);
                }
            }

            if (environment == Environment.SERVER
                    && workshopIndices.size() > 1
                    && workshopItemIds.stream().anyMatch(workshopItems::contains)) {
                Set<String> selected = new LinkedHashSet<>(workshopItemIds);
                selected.retainAll(workshopItems);
                Set<String> ignored = new LinkedHashSet<>(workshopItemIds);
                ignored.removeAll(selected);
                for (int index : workshopIndices) {
                    String itemId = workshopItemId(probes.get(index).modDirectory());
                    if (!workshopItems.contains(itemId)) {
                        probes.set(index, null);
                    }
                }
                if (!ignored.isEmpty()) {
                    LOGGER.warn(
                            "Mod [{}] has multiple Workshop copies {}; server profile selects WorkshopItems {} "
                                    + "and ignores {}",
                            modId,
                            workshopItemIds,
                            selected,
                            ignored
                    );
                }
            }

            List<String> remaining = new ArrayList<>();
            for (int index : group) {
                ModProbe probe = probes.get(index);
                if (probe != null) {
                    remaining.add(describeModProbe(probe));
                }
            }
            if (remaining.size() > 1) {
                String message = "Duplicate active copies of mod [" + modId + "]: " + String.join(", ", remaining);
                LOGGER.warn(message);
                if (strict) {
                    errors.add(message);
                }
            }
        }
    }

    private static String describeModProbe(ModProbe probe) {
        String itemId = workshopItemId(probe.modDirectory());
        return (itemId == null ? "local mod" : "Workshop item [" + itemId + "]")
                + " at [" + probe.modDirectory() + "]";
    }

    private static void applyFailure(ScanFailure failure, Set<String> errors) {
        if (failure == null) {
            return;
        }
        errors.add(failure.message());
        LOGGER.warn(failure.message(), failure.cause());
    }

    private ModProbe probeMod(Path modDirectory, Set<String> activeMods) {
        Path commonDirectory = modDirectory.resolve(COMMON_DIRECTORY);
        Set<String> modErrors = new LinkedHashSet<>();
        List<Path> versionDirectories = versionDirectories(modDirectory, modErrors);
        Path selectedDirectory = versionDirectories.isEmpty() ? null : versionDirectories.get(0);

        ModInfo selectedInfo = selectedDirectory == null
                ? null
                : ModConfigurationReader.parseModInfo(
                        selectedDirectory.resolve("mod.info"), selectedDirectory, modErrors);

        ModInfo commonInfo = Files.isDirectory(commonDirectory)
                ? ModConfigurationReader.parseModInfo(
                        commonDirectory.resolve("mod.info"), commonDirectory, modErrors)
                : null;

        String modId = firstNonBlank(
                selectedInfo != null ? selectedInfo.id() : null,
                commonInfo != null ? commonInfo.id() : null,
                modDirectory.getFileName().toString()
        );

        if (!activeMods.contains(modId.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return new ModProbe(
                modDirectory,
                selectedDirectory,
                selectedInfo,
                commonInfo,
                modId,
                List.copyOf(modErrors)
        );
    }

    private static void activateMod(
            ModProbe probe,
            Map<Path, PluginArchive> archives,
            Set<String> errors
    ) {
        if (probe == null) {
            return;
        }

        for (String modError : probe.modErrors()) {
            errors.add(modError);
            LOGGER.warn(modError);
        }

        Path modDirectory = probe.modDirectory();
        Path commonDirectory = modDirectory.resolve(COMMON_DIRECTORY);
        Path selectedDirectory = probe.selectedDirectory();
        Path versionFallback = selectedDirectory != null ? selectedDirectory : commonDirectory;
        ModInfo selectedInfo = probe.selectedInfo();
        ModInfo commonInfo = probe.commonInfo();
        String modId = probe.modId();

        if (selectedInfo == null && commonInfo == null) {
            return;
        }

        String modName = firstNonBlank(
                selectedInfo != null ? selectedInfo.name() : null,
                commonInfo != null ? commonInfo.name() : null,
                modId
        );
        String modAuthor = firstNonBlank(
                selectedInfo != null ? selectedInfo.author() : null,
                commonInfo != null ? commonInfo.author() : null,
                ""
        );
        String workshopId = workshopItemId(modDirectory);

        Path realModRoot;
        try {
            realModRoot = modDirectory.toRealPath();
        } catch (IOException e) {
            String message = "Failed to resolve mod directory [" + modDirectory + "]: " + e.getMessage();
            errors.add(message);
            LOGGER.warn(message, e);
            return;
        }

        int discovered = 0;
        boolean selectedDeclaresJars = selectedInfo != null && !selectedInfo.jarEntries().isEmpty();

        if (selectedInfo != null) {
            Path selectedFallback = selectedDirectory.equals(commonDirectory)
                    ? versionFallback
                    : commonDirectory;
            discovered += addJarCandidates(
                    selectedInfo, selectedFallback, realModRoot, modId, modName, modAuthor, workshopId, archives, errors
            );
        }

        // A version-specific mod.info overrides common jar declarations. common remains the fallback
        // when the selected version does not declare any jarPlugins entries.
        if (!selectedDeclaresJars && commonInfo != null && !commonDirectory.equals(selectedDirectory)) {
            Path commonFallback = selectedDirectory != null ? selectedDirectory : versionFallback;
            discovered += addJarCandidates(
                    commonInfo, commonFallback, realModRoot, modId, modName, modAuthor, workshopId, archives, errors
            );
        }

        if (discovered > 0) {
            LOGGER.info(
                    "Discovered {} plugin archive(s) from {} [{}] at [{}]",
                    discovered,
                    workshopId != null ? "Workshop item " + workshopId : "local mod",
                    modId,
                    modDirectory
            );
        }
    }

    /**
     * Selects a version directory using the game version.
     * <p>
     * The highest directory at or below the game version wins. When every directory is newer than the game,
     * the nearest newer directory is used. If the game version is unknown, the newest directory is selected.
     *
     * @param modDirectory mod root directory
     * @param errors       mod-local errors retained until the mod is known to be active
     * @return zero or one selected version directory
     */
    private List<Path> versionDirectories(Path modDirectory, Set<String> errors) {
        List<VersionedDirectory> candidates = new ArrayList<>(3);

        try (DirectoryStream<Path> versions = Files.newDirectoryStream(modDirectory, VERSION_DIRECTORY_PATTERN)) {
            for (Path version : versions) {
                if (!Files.isDirectory(version)) {
                    continue;
                }

                Version parsed = parseVersion(version.getFileName().toString());
                if (parsed != null) {
                    candidates.add(new VersionedDirectory(version, parsed));
                }
            }
        } catch (IOException e) {
            if (e instanceof NoSuchFileException) {
                LOGGER.debug("Version directory disappeared before it could be scanned [{}]", modDirectory, e);
            } else {
                errors.add("Failed to enumerate version directories in [" + modDirectory + "]: " + e.getMessage());
            }
        } catch (DirectoryIteratorException e) {
            IOException cause = e.getCause();
            if (cause instanceof NoSuchFileException) {
                LOGGER.debug("Version directory disappeared while it was being scanned [{}]", modDirectory, cause);
            } else {
                errors.add("Failed to enumerate version directories in [" + modDirectory + "]: " + cause.getMessage());
            }
        }

        if (candidates.isEmpty()) {
            return List.of();
        }

        candidates.sort(Comparator.comparing(VersionedDirectory::version));

        VersionedDirectory selected = null;
        if (gameVersion != null) {
            for (VersionedDirectory candidate : candidates) {
                if (candidate.version().compareTo(gameVersion) <= 0) {
                    selected = candidate;
                }
            }

            if (selected == null) {
                for (VersionedDirectory candidate : candidates) {
                    if (candidate.version().compareTo(gameVersion) > 0) {
                        selected = candidate;
                        break;
                    }
                }
            }
        }

        if (selected == null) {
            selected = candidates.get(candidates.size() - 1);
        }

        return List.of(selected.directory());
    }

    private static int addJarCandidates(
            ModInfo info,
            Path fallbackDirectory,
            Path realModRoot,
            String modId,
            String modName,
            String modAuthor,
            String workshopId,
            Map<Path, PluginArchive> archives,
            Set<String> errors
    ) {
        int before = archives.size();

        for (JarEntry entry : info.jarEntries()) {
            Path resolved = resolveJar(entry, fallbackDirectory, realModRoot, modId, errors);
            if (resolved != null) {
                Map<String, String> attributes = new LinkedHashMap<>();
                if (workshopId != null) {
                    attributes.put(PluginArchive.ATTRIBUTE_WORKSHOP_ID, workshopId);
                }
                if (!modAuthor.isBlank()) {
                    attributes.put(PluginArchive.ATTRIBUTE_AUTHOR, modAuthor);
                }
                archives.putIfAbsent(
                        resolved,
                        new PluginArchive(
                                resolved.toFile(),
                                modId,
                                modName,
                                workshopId != null ? PluginArchive.SOURCE_WORKSHOP : PluginArchive.SOURCE_MOD,
                                attributes,
                                false
                        )
                );
            }
        }

        return archives.size() - before;
    }

    private static Path resolveJar(
            JarEntry entry,
            Path fallbackDirectory,
            Path realModRoot,
            String modId,
            Set<String> errors
    ) {
        // mod.info is authored on any platform, so treat backslashes as path separators everywhere.
        String normalizedValue = entry.value().replace('\\', '/');
        Path relative;
        try {
            relative = Path.of(normalizedValue);
        } catch (RuntimeException e) {
            String message = "Invalid jarPlugins path [" + entry.value() + "] in mod [" + modId
                    + "]: " + e.getMessage();
            errors.add(message);
            LOGGER.warn(message, e);
            return null;
        }

        if (WINDOWS_DRIVE_PATH_PATTERN.matcher(normalizedValue).find()
                || relative.isAbsolute() || relative.getRoot() != null) {
            String message = "Absolute or rooted jarPlugins path [" + entry.value()
                    + "] is not allowed in mod [" + modId + "]";
            errors.add(message);
            LOGGER.warn(message);
            return null;
        }

        if (containsParentTraversal(relative)) {
            String message = "jarPlugins path [" + entry.value() + "] must not contain '..' in mod [" + modId + "]";
            errors.add(message);
            LOGGER.warn(message);
            return null;
        }

        Path primary = resolveInsideMod(relative, entry.baseDirectory(), realModRoot, errors);
        if (primary != null) {
            LOGGER.debug("Resolved plugin archive [{}] from mod [{}] via [{}]", primary, modId, entry.baseDirectory());
            return primary;
        }

        Path fallback = resolveInsideMod(relative, fallbackDirectory, realModRoot, errors);
        if (fallback != null) {
            LOGGER.debug("Resolved plugin archive [{}] from mod [{}] via [{}]", fallback, modId, fallbackDirectory);
            return fallback;
        }

        String message = "Plugin archive [" + entry.value() + "] listed in [" + entry.baseDirectory()
                + "] for mod [" + modId + "] was not found";
        errors.add(message);
        LOGGER.warn(message);
        return null;
    }

    private static boolean containsParentTraversal(Path path) {
        for (Path part : path) {
            if ("..".equals(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static Path resolveInsideMod(
            Path relative,
            Path baseDirectory,
            Path realModRoot,
            Set<String> errors
    ) {
        if (baseDirectory == null) {
            return null;
        }

        Path candidate = baseDirectory.resolve(relative).toAbsolutePath().normalize();
        if (!Files.isRegularFile(candidate)) {
            return null;
        }

        try {
            Path realCandidate = candidate.toRealPath();
            if (!realCandidate.startsWith(realModRoot)) {
                String message = "Rejected jarPlugins path outside mod directory: [" + relative
                        + "] in [" + baseDirectory + "]";
                errors.add(message);
                LOGGER.warn(message);
                return null;
            }
            return realCandidate;
        } catch (IOException e) {
            String message = "Failed to resolve plugin archive [" + candidate + "]: " + e.getMessage();
            LOGGER.warn(message, e);
            return null;
        }
    }

    private Path findSteamApps() {
        Path current = gameRoot;
        while (current != null) {
            Path name = current.getFileName();
            if (name != null && name.toString().equalsIgnoreCase("steamapps")) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private static String workshopItemId(Path modDirectory) {
        String normalized = modDirectory.toString().replace('\\', '/') + "/";
        Matcher matcher = WORKSHOP_ITEM_PATTERN.matcher(normalized);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static Version parseVersion(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        String normalized = value.trim();
        if (normalized.matches("\\d+")) {
            normalized += ".0.0";
        } else if (normalized.matches("\\d+\\.\\d+")) {
            normalized += ".0";
        }

        try {
            return Version.parse(normalized);
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /**
     * Reads active-mod configuration and mod.info without selecting discovery layers or resolving archive paths.
     * Errors remain in the caller's collection so orchestration can defer mod-local diagnostics until activation.
     */
    private static final class ModConfigurationReader {
        private static final String JAR_SEPARATOR_PATTERN = "[;,]";

        private ModConfigurationReader() {
        }

        private static Set<String> readClientActiveMods(Path file, Set<String> errors) {
            if (Files.notExists(file)) {
                LOGGER.debug("Active client mod list not found: [{}]", file);
                return Set.of();
            }

            Set<String> activeMods = new HashSet<>();
            boolean inModsBlock = false;

            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                boolean firstLine = true;

                while ((line = reader.readLine()) != null) {
                    if (firstLine) {
                        line = stripBom(line);
                        firstLine = false;
                    }

                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }

                    if (!inModsBlock) {
                        if (startsWithIgnoreCase(trimmed, "mods")) {
                            char next = trimmed.length() > 4 ? trimmed.charAt(4) : ' ';
                            if (Character.isWhitespace(next) || next == '{') {
                                inModsBlock = true;
                            }
                        }
                        continue;
                    }

                    if (trimmed.startsWith("}")) {
                        inModsBlock = false;
                        continue;
                    }

                    int separator = trimmed.indexOf('=');
                    if (separator < 0) {
                        continue;
                    }

                    String key = trimmed.substring(0, separator).trim();
                    if (!key.equalsIgnoreCase("mod")) {
                        continue;
                    }

                    String modId = stripTrailingComma(trimmed.substring(separator + 1));
                    if (!modId.isEmpty()) {
                        activeMods.add(modId.toLowerCase(Locale.ROOT));
                    }
                }
            } catch (IOException e) {
                errors.add("Failed to read active client mod list [" + file + "]: " + e.getMessage());
                LOGGER.warn("Failed to read active client mod list [{}]", file, e);
                return Set.of();
            }

            return activeMods;
        }

        private static ActiveMods readServerActiveMods(Path file, Set<String> errors) {
            if (Files.notExists(file)) {
                LOGGER.debug("Dedicated-server configuration not found: [{}]", file);
                return new ActiveMods(Set.of(), Set.of());
            }

            Set<String> activeMods = new HashSet<>();
            Set<String> workshopItems = new HashSet<>();
            boolean modsRead = false;
            boolean workshopItemsRead = false;

            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                boolean firstLine = true;

                while ((line = reader.readLine()) != null) {
                    if (firstLine) {
                        line = stripBom(line);
                        firstLine = false;
                    }

                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }

                    int separator = trimmed.indexOf('=');
                    if (separator < 0) {
                        continue;
                    }

                    String key = trimmed.substring(0, separator).trim();
                    if (key.equalsIgnoreCase("Mods") && !modsRead) {
                        for (String entry : trimmed.substring(separator + 1).split(JAR_SEPARATOR_PATTERN)) {
                            String modId = entry.trim();
                            if (!modId.isEmpty()) {
                                activeMods.add(modId.toLowerCase(Locale.ROOT));
                            }
                        }
                        modsRead = true;
                    } else if (key.equalsIgnoreCase("WorkshopItems") && !workshopItemsRead) {
                        for (String entry : trimmed.substring(separator + 1).split(JAR_SEPARATOR_PATTERN)) {
                            String itemId = entry.trim();
                            if (!itemId.isEmpty()) {
                                workshopItems.add(itemId);
                            }
                        }
                        workshopItemsRead = true;
                    }
                    if (modsRead && workshopItemsRead) {
                        break;
                    }
                }
            } catch (IOException e) {
                errors.add("Failed to read dedicated-server configuration [" + file + "]: " + e.getMessage());
                LOGGER.warn("Failed to read dedicated-server configuration [{}]", file, e);
                return new ActiveMods(Set.of(), Set.of());
            }

            return new ActiveMods(activeMods, workshopItems);
        }

        private static ModInfo parseModInfo(Path modInfo, Path baseDirectory, Set<String> errors) {
            if (Files.notExists(modInfo)) {
                return null;
            }

            if (!Files.isRegularFile(modInfo)) {
                errors.add("Failed to read mod.info [" + modInfo + "]: not a regular file");
                return null;
            }

            String id = null;
            String name = null;
            String author = null;
            List<JarEntry> jarEntries = new ArrayList<>();

            try (BufferedReader reader = Files.newBufferedReader(modInfo, StandardCharsets.UTF_8)) {
                String line;
                boolean firstLine = true;

                while ((line = reader.readLine()) != null) {
                    if (firstLine) {
                        line = stripBom(line);
                        firstLine = false;
                    }

                    int separator = line.indexOf('=');
                    if (separator < 0) {
                        continue;
                    }

                    String key = line.substring(0, separator).trim();
                    String value = unquote(line.substring(separator + 1).trim());

                    if (key.equalsIgnoreCase("id")) {
                        if (id == null || id.isBlank()) {
                            id = value;
                        }
                    } else if (key.equalsIgnoreCase("name")) {
                        if (name == null || name.isBlank()) {
                            name = DisplayText.sanitizeSingleLine(value);
                        }
                    } else if (key.equalsIgnoreCase("author") || key.equalsIgnoreCase("authors")) {
                        if (author == null || author.isBlank()) {
                            author = DisplayText.sanitizeSingleLine(value);
                        }
                    } else if (key.equalsIgnoreCase(ZomboidConstants.JAR_PLUGINS_KEY)) {
                        for (String entry : value.split(JAR_SEPARATOR_PATTERN)) {
                            String jarPath = entry.trim();
                            if (!jarPath.isEmpty()) {
                                jarEntries.add(new JarEntry(jarPath, baseDirectory));
                            }
                        }
                    }
                }
            } catch (IOException e) {
                if (e instanceof NoSuchFileException) {
                    LOGGER.debug("mod.info disappeared before it could be read [{}]", modInfo, e);
                } else {
                    errors.add("Failed to read mod.info [" + modInfo + "]: " + e.getMessage());
                }
                return null;
            }

            return new ModInfo(id, name, author, List.copyOf(jarEntries));
        }

        private static String stripTrailingComma(String value) {
            int comma = value.indexOf(',');
            if (comma >= 0) {
                value = value.substring(0, comma);
            }
            return value.trim();
        }

        private static String unquote(String value) {
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                return value.substring(1, value.length() - 1);
            }
            return value;
        }

        private static String stripBom(String value) {
            if (!value.isEmpty() && value.charAt(0) == '\uFEFF') {
                return value.substring(1);
            }
            return value;
        }

        private static boolean startsWithIgnoreCase(String value, String prefix) {
            return value.regionMatches(true, 0, prefix, 0, prefix.length());
        }
    }

    private record ActiveMods(Set<String> modIds, Set<String> workshopItems) {
    }

    private record ScanStep(List<Path> modDirectories, ScanFailure failure) {
    }

    private record ScanFailure(String message, IOException cause) {
    }

    private record ModProbe(
            Path modDirectory,
            Path selectedDirectory,
            ModInfo selectedInfo,
            ModInfo commonInfo,
            String modId,
            List<String> modErrors
    ) {
    }

    private record VersionedDirectory(Path directory, Version version) {
    }

    private record ModInfo(String id, String name, String author, List<JarEntry> jarEntries) {
    }

    private record JarEntry(String value, Path baseDirectory) {
    }
}
