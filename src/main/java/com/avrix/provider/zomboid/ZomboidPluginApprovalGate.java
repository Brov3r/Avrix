package com.avrix.provider.zomboid;

import com.avrix.api.GameProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.provider.zomboid.ZomboidApprovalStore.StoredDecision;
import com.avrix.provider.zomboid.approval.ZomboidApprovalDecision;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import com.avrix.provider.zomboid.approval.ZomboidApprovalFrontend;
import com.avrix.provider.zomboid.approval.ZomboidApprovalResponse;
import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Applies the {@code avrix.plugin.policy} policy to plugin archives discovered from active Project Zomboid mods.
 * <p>
 * Decisions are bound to the SHA-256 of the archive and stored in one file under the provider's configuration root,
 * {@link GameProvider#getConfigRoot()}. Pending archives are collected in memory and resolved through a
 * {@link ZomboidApprovalFrontend} before the loader retries them in the same process launch.
 */
public final class ZomboidPluginApprovalGate implements PluginApprovalGate {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidPluginApprovalGate.class);

    private static final String POLICY_PROMPT = "prompt";
    private static final String POLICY_DENY_NEW = "deny-new";
    private static final String POLICY_ALLOW_ALL = "allow-all";

    private final ZomboidApprovalStore store;
    private final Environment environment;
    private final Supplier<ZomboidApprovalFrontend> frontendSupplier;
    private Policy policy;
    private ZomboidApprovalFrontend frontend;

    private final Map<String, Boolean> sessionDecisions = new HashMap<>();
    private final Set<String> resolvedThisSession = new HashSet<>();
    private final List<ZomboidApprovalEntry> pending = new ArrayList<>();
    private final Set<String> pendingHashes = new HashSet<>();

    /**
     * Creates an approval gate.
     *
     * @param configRoot  per-user directory for the persistent approval store
     * @param environment active runtime environment; also selects the effective mixins shown for approval
     * @param policyValue configured policy value, or {@code null} for the environment default
     * @param frontend    frontend used to resolve pending archives
     * @throws NullPointerException if {@code configRoot} is null
     */
    public ZomboidPluginApprovalGate(
            Path configRoot,
            Environment environment,
            String policyValue,
            ZomboidApprovalFrontend frontend
    ) {
        this(configRoot, environment, policyValue, () -> frontend, false);
        resolveFrontend();
    }

    /**
     * Creates an approval gate that opens its store and creates its frontend only when needed.
     *
     * @param configRoot       per-user directory for the persistent approval store
     * @param environment      active runtime environment; also selects the effective mixins shown for approval
     * @param policyValue      configured policy value, or {@code null} for the environment default
     * @param frontendSupplier supplier of the frontend used to resolve pending archives
     * @param captureConsole   whether an explicitly configured console frontend should be captured eagerly
     * @throws NullPointerException if {@code configRoot} or {@code frontendSupplier} is null
     */
    ZomboidPluginApprovalGate(
            Path configRoot,
            Environment environment,
            String policyValue,
            Supplier<ZomboidApprovalFrontend> frontendSupplier,
            boolean captureConsole
    ) {
        Path normalizedConfigRoot = Objects.requireNonNull(configRoot, "Config root cannot be null")
                .toAbsolutePath()
                .normalize();

        this.frontendSupplier = Objects.requireNonNull(frontendSupplier, "Frontend supplier cannot be null");
        this.environment = environment == null ? Environment.CLIENT : environment;
        this.policy = resolvePolicy(this.environment, policyValue);
        if (captureConsole && this.policy == Policy.PROMPT) {
            // Preserve the original stdout writer when console approval may prompt after stream redirection.
            resolveFrontend();
        }
        this.store = new ZomboidApprovalStore(normalizedConfigRoot, LOGGER);
        LOGGER.info("Workshop plugin approval policy: [{}]", policy.displayName);
    }

    /**
     * Evaluates one archive against the configured policy.
     *
     * @param archive  discovered plugin archive
     * @param metadata parsed plugin metadata
     * @return approval status
     */
    @Override
    public synchronized Status evaluate(PluginArchive archive, Metadata metadata) {
        return evaluateInternal(archive, metadata, null);
    }

    /**
     * Evaluates one archive against the configured policy using a pre-computed content hash.
     *
     * @param archive     discovered plugin archive
     * @param metadata    parsed plugin metadata
     * @param contentHash lowercase SHA-256 of the archive, or {@code null} to compute it
     * @return approval status
     */
    @Override
    public synchronized Status evaluate(PluginArchive archive, Metadata metadata, String contentHash) {
        return evaluateInternal(archive, metadata, contentHash);
    }

    /**
     * Resolves all pending archives through the configured frontend and persists decisions when requested.
     * <p>
     * Previously unsaved decisions are retried even when no archives are pending, so a temporary store failure does
     * not strand them until the next approval batch.
     */
    @Override
    public synchronized void flushPending() {
        if (pending.isEmpty()) {
            store.flush();
            return;
        }

        List<ZomboidApprovalEntry> batch = List.copyOf(pending);
        LOGGER.info("Waiting for user approval of {} plugin archive(s)", batch.size());
        ZomboidApprovalResponse response = null;
        try {
            response = resolveFrontend().request(batch);
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Approval frontend failed; pending plugins will be skipped", throwable);
        }

        applyResponse(batch, response);
        pending.clear();
        pendingHashes.clear();
        for (ZomboidApprovalEntry entry : batch) {
            resolvedThisSession.add(entry.sha256());
        }

        store.flush();
    }

    private ZomboidApprovalFrontend resolveFrontend() {
        ZomboidApprovalFrontend resolved = frontend;
        if (resolved == null) {
            resolved = frontendSupplier.get();
            if (resolved == null) {
                resolved = ZomboidApprovalFrontend.denyAll();
            }
            frontend = resolved;
            if (policy == Policy.PROMPT
                    && environment == Environment.SERVER
                    && !resolved.supportsInteractivePrompt()) {
                policy = Policy.DENY_NEW;
                LOGGER.warn(
                        "Plugin policy [prompt] has no interactive approval frontend on a dedicated server; "
                                + "using [deny-new]"
                );
            }
        }
        return resolved;
    }

    private Status evaluateInternal(PluginArchive archive, Metadata metadata, String contentHash) {
        if (archive.trusted()) {
            return Status.APPROVED;
        }

        if (policy == Policy.ALLOW_ALL) {
            return Status.APPROVED;
        }

        String modId = archive.sourceId();
        if (modId == null || modId.isBlank()) {
            LOGGER.warn("Plugin archive [{}] has no source mod ID; denying", archive.file());
            return Status.DENIED;
        }

        String sha256;
        if (contentHash != null && !contentHash.isBlank()) {
            sha256 = contentHash;
        } else {
            try {
                sha256 = sha256(archive.file().toPath());
            } catch (IOException e) {
                LOGGER.warn("Failed to hash plugin archive [{}]; denying", archive.file(), e);
                return Status.DENIED;
            }
        }

        Boolean sessionDecision = sessionDecisions.get(sha256);
        if (sessionDecision != null) {
            return sessionDecision ? Status.APPROVED : Status.DENIED;
        }

        StoredDecision stored = store.get(sha256);
        if (stored != null) {
            return stored.allow() ? Status.APPROVED : Status.DENIED;
        }

        if (policy == Policy.PROMPT && environment == Environment.SERVER && frontend == null) {
            resolveFrontend();
        }

        if (policy == Policy.DENY_NEW) {
            LOGGER.info(
                    "Skipping unapproved plugin [{}] from mod [{}] (policy=deny-new, sha256={})",
                    pluginId(metadata),
                    modId,
                    sha256
            );
            return Status.DENIED;
        }

        if (resolvedThisSession.contains(sha256)) {
            return Status.PENDING;
        }

        if (!pendingHashes.contains(sha256)) {
            try {
                pending.add(createEntry(archive, metadata, modId, sha256));
            } catch (IllegalArgumentException e) {
                LOGGER.warn(
                        "Plugin [{}] exceeds approval metadata limits; denying: {}",
                        pluginId(metadata),
                        e.getMessage()
                );
                return Status.DENIED;
            }
            pendingHashes.add(sha256);
            LOGGER.info(
                    "Plugin [{}] from mod [{}] is pending approval sha256={}",
                    pluginId(metadata),
                    modId,
                    sha256
            );
        }

        return Status.PENDING;
    }

    private ZomboidApprovalEntry createEntry(
            PluginArchive archive,
            Metadata metadata,
            String modId,
            String sha256
    ) {
        Path jarPath = archive.file().toPath().toAbsolutePath().normalize();
        long size = 0L;
        long modified = 0L;
        try {
            size = Files.size(jarPath);
            modified = Files.getLastModifiedTime(jarPath).toMillis();
        } catch (IOException e) {
            LOGGER.debug("Failed to read plugin archive attributes [{}]", jarPath, e);
        }

        String displayName = metadata != null && metadata.name() != null && !metadata.name().isBlank()
                ? metadata.name()
                : archive.file().getName();
        String modAuthor = archive.attributes().getOrDefault(PluginArchive.ATTRIBUTE_AUTHOR, "");
        if (modAuthor.isBlank() && metadata != null && !metadata.authors().isEmpty()) {
            modAuthor = String.join(", ", metadata.authors());
        }
        String workshopId = archive.attributes().getOrDefault(PluginArchive.ATTRIBUTE_WORKSHOP_ID, "");
        String pluginIdentity = pluginId(metadata);

        return new ZomboidApprovalEntry(
                modId,
                pluginIdentity,
                modAuthor,
                displayName,
                archive.sourceType(),
                archive.sourceName(),
                workshopId,
                jarPath,
                sha256,
                size,
                modified,
                store.previousHash(modId, pluginIdentity, sha256),
                metadata == null ? List.of() : metadata.mixinsFor(environment)
        );
    }

    private void applyResponse(List<ZomboidApprovalEntry> batch, ZomboidApprovalResponse response) {
        if (response == null || response.decisions().isEmpty()) {
            LOGGER.info("No plugin approval decisions were returned; pending archives will be skipped");
            return;
        }

        Map<String, ZomboidApprovalEntry> batchByHash = new HashMap<>();
        for (ZomboidApprovalEntry entry : batch) {
            batchByHash.put(entry.sha256(), entry);
        }

        Set<String> seen = new HashSet<>();
        for (ZomboidApprovalDecision decision : response.decisions()) {
            if (decision == null || decision.sha256().isBlank() || !batchByHash.containsKey(decision.sha256())
                    || !seen.add(decision.sha256())) {
                LOGGER.error("Rejecting invalid plugin approval response for batch of {} archive(s)", batch.size());
                return;
            }
        }

        for (ZomboidApprovalDecision decision : response.decisions()) {
            sessionDecisions.put(decision.sha256(), decision.allow());
            if (!response.persist()) {
                continue;
            }
            if (!store.isAvailable()) {
                LOGGER.warn("Approval store is unavailable; decision for {} is session-only", decision.sha256());
                continue;
            }

            ZomboidApprovalEntry entry = batchByHash.get(decision.sha256());
            StoredDecision stored = new StoredDecision(
                    decision.sha256(),
                    decision.allow(),
                    System.currentTimeMillis(),
                    entry.modId(),
                    entry.sourceType(),
                    entry.sourceName(),
                    entry.workshopId(),
                    entry.pluginId()
            );
            store.remember(stored);
        }
    }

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

        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hex.append(String.format("%02x", value & 0xFF));
        }
        return hex.toString();
    }

    private static Policy resolvePolicy(Environment environment, String policyValue) {
        Policy fallback = environment == Environment.SERVER ? Policy.DENY_NEW : Policy.PROMPT;
        if (policyValue == null || policyValue.isBlank()) {
            return fallback;
        }

        Policy resolved = switch (policyValue.trim().toLowerCase(Locale.ROOT)) {
            case POLICY_PROMPT -> Policy.PROMPT;
            case POLICY_DENY_NEW -> Policy.DENY_NEW;
            case POLICY_ALLOW_ALL -> Policy.ALLOW_ALL;
            default -> {
                LOGGER.warn("Unknown plugin policy [{}]; using [{}]", policyValue, fallback.displayName);
                yield fallback;
            }
        };

        if (resolved == Policy.ALLOW_ALL) {
            LOGGER.warn("Plugin policy [allow-all] is enabled; Workshop Java plugins will load without approval");
        }
        return resolved;
    }

    private static String pluginId(Metadata metadata) {
        return metadata == null ? "unknown" : metadata.id();
    }

    private enum Policy {
        /**
         * Ask the user for each new archive.
         */
        PROMPT("prompt"),
        /**
         * Deny newly discovered archives by default.
         */
        DENY_NEW("deny-new"),
        /**
         * Allow all archives without prompting.
         */
        ALLOW_ALL("allow-all");

        private final String displayName;

        Policy(String displayName) {
            this.displayName = displayName;
        }
    }
}
