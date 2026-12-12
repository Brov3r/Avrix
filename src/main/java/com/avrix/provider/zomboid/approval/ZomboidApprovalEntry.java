package com.avrix.provider.zomboid.approval;

import com.avrix.utils.DisplayText;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * One Java plugin archive that requires a user decision.
 *
 * @param modId                source mod identifier
 * @param pluginId             plugin identifier from the archive metadata
 * @param modAuthor            author declared by the source mod, or an empty string when unavailable
 * @param displayName          human-readable plugin name from the archive metadata
 * @param sourceType           source kind, such as {@code workshop} or {@code mod}
 * @param sourceName           human-readable source name
 * @param workshopId           Steam Workshop item identifier, or an empty string when unavailable
 * @param jarPath              absolute path to the plugin JAR
 * @param sha256               lowercase SHA-256 of the JAR
 * @param size                 JAR size in bytes
 * @param modifiedEpochMillis  last-modified time in epoch milliseconds, or {@code 0} when unavailable
 * @param previousSha256       previously approved hash for the same plugin in the same mod, or an empty string
 * @param mixinClasses         effective mixin transformer class names for the active environment
 */
public record ZomboidApprovalEntry(
        String modId,
        String pluginId,
        String modAuthor,
        String displayName,
        String sourceType,
        String sourceName,
        String workshopId,
        Path jarPath,
        String sha256,
        long size,
        long modifiedEpochMillis,
        String previousSha256,
        List<String> mixinClasses
) {

    /**
     * Creates a validated approval entry.
     * <p>
     * Human-readable names are sanitized and truncated for presentation. Identifiers, hashes, paths, and mixin
     * declarations are never sanitized or truncated; oversized values are rejected instead.
     *
     * @param modId source mod identifier, or {@code null} for an empty identifier
     * @param pluginId archive metadata identifier, or {@code null} for an empty identifier
     * @param modAuthor optional author display text to sanitize and truncate
     * @param displayName optional plugin display name to sanitize and truncate
     * @param sourceType source kind, or {@code null} for an empty value
     * @param sourceName optional source display name to sanitize and truncate
     * @param workshopId optional Workshop item identifier
     * @param jarPath non-null path of the archive requiring approval
     * @param sha256 non-null archive content hash
     * @param size reported archive size in bytes
     * @param modifiedEpochMillis reported last-modified time, or zero when unavailable
     * @param previousSha256 previously approved hash, or {@code null} when unavailable
     * @param mixinClasses effective mixin declarations to normalize, or {@code null} for none
     * @throws NullPointerException if {@code jarPath} or {@code sha256} is null
     * @throws IllegalArgumentException if identity fields, paths, or mixin declarations exceed approval limits
     */
    public ZomboidApprovalEntry {
        modId = Objects.requireNonNullElse(modId, "");
        pluginId = Objects.requireNonNullElse(pluginId, "");
        modAuthor = ApprovalLimits.displayText(
                DisplayText.sanitizeSingleLine(Objects.requireNonNullElse(modAuthor, ""))
        );
        displayName = ApprovalLimits.displayText(
                DisplayText.sanitizeSingleLine(Objects.requireNonNullElse(displayName, ""))
        );
        sourceType = Objects.requireNonNullElse(sourceType, "");
        sourceName = ApprovalLimits.displayText(
                DisplayText.sanitizeSingleLine(Objects.requireNonNullElse(sourceName, ""))
        );
        workshopId = Objects.requireNonNullElse(workshopId, "");
        jarPath = Objects.requireNonNull(jarPath, "JAR path cannot be null");
        sha256 = Objects.requireNonNull(sha256, "SHA-256 cannot be null");
        previousSha256 = Objects.requireNonNullElse(previousSha256, "");
        for (String identity : List.of(modId, pluginId, sourceType, workshopId, sha256, previousSha256)) {
            ApprovalLimits.requireLength(identity, ApprovalLimits.MAX_IDENTIFIER_CHARACTERS, "Identity field");
        }
        ApprovalLimits.requireLength(jarPath.toString(), ApprovalLimits.MAX_FIELD_CHARACTERS, "Archive path");
        if (mixinClasses != null && mixinClasses.size() > ApprovalLimits.MAX_MIXINS) {
            throw new IllegalArgumentException("Too many mixin declarations for approval");
        }
        mixinClasses = List.copyOf(mixinClasses == null ? List.of() : mixinClasses.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .distinct()
                .toList());
        int mixinCharacters = 0;
        for (String mixin : mixinClasses) {
            ApprovalLimits.requireLength(mixin, ApprovalLimits.MAX_IDENTIFIER_CHARACTERS, "Mixin class name");
            mixinCharacters += mixin.length() + 1;
        }
        if (mixinCharacters > ApprovalLimits.MAX_FIELD_CHARACTERS) {
            throw new IllegalArgumentException("Mixin declarations exceed approval text limit");
        }
    }

    /**
     * Returns the source mod identifier sanitized for console or UI presentation.
     * <p>
     * The returned value never contains ISO control characters or bidirectional formatting controls. {@link #modId()}
     * remains the exact identity value used by the approval store and protocol.
     *
     * @return sanitized single-line display form of the source mod identifier
     */
    public String displayModId() {
        return DisplayText.sanitizeSingleLine(modId);
    }
}
