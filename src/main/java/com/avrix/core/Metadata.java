package com.avrix.core;

import com.avrix.utils.Constants;
import com.avrix.utils.DisplayText;
import com.avrix.utils.PluginIdentifiers;
import com.avrix.utils.VersionValidation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable metadata descriptor for an Avrix plugin or runtime game provider.
 * <p>
 * Encapsulates all declarative manifest information parsed from {@code metadata.yml} or synthesized by an
 * active game provider. Used for topological dependency sorting, environment filtering, and mixin bootstrap
 * configuration.
 * <p>
 * Metadata schema {@code 1} stores a single main entrypoint and a flat mixin list. Metadata schema {@code 2}
 * additionally stores client- and server-specific entrypoints and mixins. The side-aware accessors
 * {@link #entrypointsFor(Environment)} and {@link #mixinsFor(Environment)} resolve the declarations that apply to a
 * concrete runtime environment, while {@link #entrypoint()} and {@link #mixins()} remain the legacy schema-1 view.
 *
 * @param schema            metadata specification schema version (mandatory, must be {@link Constants#METADATA_SCHEMA}
 *                          or {@link Constants#METADATA_SCHEMA_2})
 * @param name              human-readable display name of the plugin (mandatory, non-blank)
 * @param description       brief summary of plugin functionality; defaults to empty string
 * @param id                unique canonical identifier (mandatory, non-blank, matching
 *                          {@link PluginIdentifiers#PATTERN})
 * @param version           semantic version string conforming to SemVer (mandatory, non-blank)
 * @param environment       target execution environment constraint; defaults to {@link Environment#BOTH}
 * @param authors           unmodifiable list of author attribution names
 * @param license           software licensing model descriptor; defaults to {@code "UNLICENSED"}
 * @param contacts          unmodifiable list of contact endpoints or repository links
 * @param dependencies      unmodifiable map of prerequisite plugin IDs to semantic version constraint ranges
 * @param loadBefore        unmodifiable list of plugin IDs that must be loaded strictly after this plugin
 * @param loadAfter         unmodifiable list of plugin IDs that must be loaded strictly before this plugin
 * @param mainEntrypoints   unmodifiable list of fully qualified entrypoint class names that apply to every environment
 * @param mixins            unmodifiable list of common fully qualified mixin class names; for schema {@code 1} this is
 *                          the complete flat mixin list
 * @param conflicts         unmodifiable list of plugin IDs declared incompatible with this plugin
 * @param clientEntrypoints unmodifiable list of fully qualified entrypoint class names that apply only on the client;
 *                          always empty for schema {@code 1}
 * @param serverEntrypoints unmodifiable list of fully qualified entrypoint class names that apply only on the server;
 *                          always empty for schema {@code 1}
 * @param clientMixins      unmodifiable list of fully qualified mixin class names that apply only on the client;
 *                          always empty for schema {@code 1}
 * @param serverMixins      unmodifiable list of fully qualified mixin class names that apply only on the server;
 *                          always empty for schema {@code 1}
 */
public record Metadata(
        int schema,
        String name,
        String description,
        String id,
        String version,
        Environment environment,
        List<String> authors,
        String license,
        List<String> contacts,
        Map<String, String> dependencies,
        List<String> loadBefore,
        List<String> loadAfter,
        List<String> mainEntrypoints,
        List<String> mixins,
        List<String> conflicts,
        List<String> clientEntrypoints,
        List<String> serverEntrypoints,
        List<String> clientMixins,
        List<String> serverMixins
) {

    /**
     * Creates metadata using the legacy schema-1 shape.
     * <p>
     * The singular entrypoint is stored as the only main entrypoint, and the flat mixin list becomes the common mixin
     * list. Client- and server-specific declarations are empty. This constructor preserves the original record
     * descriptor for source and binary compatibility.
     *
     * @param schema       metadata specification schema version
     * @param name         human-readable display name of the plugin
     * @param description  brief summary of plugin functionality
     * @param id           unique canonical identifier
     * @param version      semantic version string
     * @param environment  target execution environment constraint
     * @param authors      list of author attribution names
     * @param license      software licensing model descriptor
     * @param contacts     list of contact endpoints or repository links
     * @param dependencies map of prerequisite plugin IDs to semantic version constraint ranges
     * @param loadBefore   list of plugin IDs that must be loaded strictly after this plugin
     * @param loadAfter    list of plugin IDs that must be loaded strictly before this plugin
     * @param entrypoint   singular main entrypoint class name, or {@code null} or blank for none
     * @param mixins       flat mixin class names
     * @param conflicts    list of plugin IDs declared incompatible with this plugin
     * @throws NullPointerException     if {@code id}, {@code name}, {@code version}, or a dependency key or value
     *                                  is null
     * @throws IllegalArgumentException if the schema, display name, version, class names, plugin identifiers,
     *                                  dependency constraints, or dependency identifiers are invalid
     */
    public Metadata(
            int schema,
            String name,
            String description,
            String id,
            String version,
            Environment environment,
            List<String> authors,
            String license,
            List<String> contacts,
            Map<String, String> dependencies,
            List<String> loadBefore,
            List<String> loadAfter,
            String entrypoint,
            List<String> mixins,
            List<String> conflicts
    ) {
        this(
                schema,
                name,
                description,
                id,
                version,
                environment,
                authors,
                license,
                contacts,
                dependencies,
                loadBefore,
                loadAfter,
                entrypoint == null ? List.of() : List.of(entrypoint),
                mixins,
                conflicts,
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );
    }

    /**
     * Compact constructor enforcing domain invariants, sanitizing display text, and collection immutability.
     * <p>
     * Display fields are sanitized for presentation: {@code name}, {@code license}, {@code authors}, and
     * {@code contacts} become single-line text, while {@code description} keeps line feeds and tabs. Identity fields
     * such as {@code id}, {@code version}, entrypoints, and mixins are validated without sanitization.
     *
     * @param schema supported metadata schema version
     * @param name non-blank display name to sanitize
     * @param description display summary, or {@code null} for an empty summary
     * @param id canonical plugin or runtime component identifier
     * @param version semantic version string
     * @param environment target environment, or {@code null} for {@link Environment#BOTH}
     * @param authors display author names, or {@code null} for no authors
     * @param license display license name, defaulting to {@code "UNLICENSED"} when missing or blank
     * @param contacts display contact endpoints, or {@code null} for no contacts
     * @param dependencies dependency identifiers and version constraints, or {@code null} for no dependencies
     * @param loadBefore identifiers to load after this component, optionally including {@code "*"}
     * @param loadAfter identifiers to load before this component, optionally including {@code "*"}
     * @param mainEntrypoints entrypoint class names shared by all runtime environments
     * @param mixins mixin class names shared by all runtime environments
     * @param conflicts identifiers of incompatible plugins
     * @param clientEntrypoints client-only entrypoint class names, requiring schema 2 when non-empty
     * @param serverEntrypoints server-only entrypoint class names, requiring schema 2 when non-empty
     * @param clientMixins client-only mixin class names, requiring schema 2 when non-empty
     * @param serverMixins server-only mixin class names, requiring schema 2 when non-empty
     * @throws NullPointerException     if {@code id}, {@code name}, {@code version}, or a dependency key or value
     *                                  is null
     * @throws IllegalArgumentException if the schema, display name, version, class names, plugin identifiers,
     *                                  dependency constraints, or dependency identifiers are invalid, or if
     *                                  side-specific declarations are used with schema {@code 1}
     */
    public Metadata {
        // Field normalization must follow the semantics of a supported schema.
        if (schema != Constants.METADATA_SCHEMA && schema != Constants.METADATA_SCHEMA_2) {
            throw new IllegalArgumentException(
                    "Unsupported metadata schema version (metadata: %d, supported: %d, %d)"
                            .formatted(schema, Constants.METADATA_SCHEMA, Constants.METADATA_SCHEMA_2)
            );
        }

        // Required strings must be present before trimming or sanitizing their contents.
        Objects.requireNonNull(id, "Plugin 'id' cannot be null");
        Objects.requireNonNull(name, "Plugin 'name' cannot be null");
        Objects.requireNonNull(version, "Plugin 'version' cannot be null");

        id = id.strip();
        name = DisplayText.sanitizeSingleLine(name);
        version = version.strip();

        if (id.isBlank()) {
            throw new IllegalArgumentException("Plugin 'id' cannot be blank");
        }
        if (name.isBlank()) {
            throw new IllegalArgumentException("Plugin 'name' cannot be blank");
        }
        if (version.isBlank()) {
            throw new IllegalArgumentException("Plugin 'version' cannot be blank");
        }
        if (id.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Plugin 'id' cannot contain whitespace");
        }
        if (id.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Plugin 'id' cannot contain control characters");
        }
        if (!PluginIdentifiers.isValid(id)) {
            throw new IllegalArgumentException(
                    "Plugin 'id' value [" + id + "] must match identifier pattern "
                            + PluginIdentifiers.PATTERN.pattern()
            );
        }

        if (!VersionValidation.isValidVersion(version)) {
            throw new IllegalArgumentException("Invalid plugin version [" + version + "]");
        }

        // Optional values retain usable defaults for runtime filtering and display.
        environment = Objects.requireNonNullElse(environment, Environment.BOTH);
        description = DisplayText.sanitizeMultiline(Objects.requireNonNullElse(description, "")).strip();
        license = DisplayText.sanitizeSingleLine(Objects.requireNonNullElse(license, "UNLICENSED"));
        if (license.isBlank()) {
            license = "UNLICENSED";
        }

        // Callers must not mutate descriptor collections after dependency resolution.
        authors = normalizeDisplayList(authors);
        contacts = normalizeDisplayList(contacts);
        mainEntrypoints = normalizeJavaNames(normalizeList(mainEntrypoints), "Plugin 'entrypoint'");
        clientEntrypoints = normalizeJavaNames(
                normalizeList(clientEntrypoints),
                "Plugin 'client entrypoints'"
        );
        serverEntrypoints = normalizeJavaNames(
                normalizeList(serverEntrypoints),
                "Plugin 'server entrypoints'"
        );
        mixins = normalizeJavaNames(normalizeList(mixins), "Plugin mixin");
        clientMixins = normalizeJavaNames(normalizeList(clientMixins), "Plugin 'client mixins'");
        serverMixins = normalizeJavaNames(normalizeList(serverMixins), "Plugin 'server mixins'");
        dependencies = normalizeDependencies(dependencies);
        loadBefore = normalizeIdentifierList(loadBefore, "Plugin 'loadBefore'", true);
        loadAfter = normalizeIdentifierList(loadAfter, "Plugin 'loadAfter'", true);
        conflicts = normalizeIdentifierList(conflicts, "Plugin 'conflicts'", false);

        // Schema 1 keeps its original single-entrypoint, flat-mixin semantics.
        if (schema == Constants.METADATA_SCHEMA) {
            if (mainEntrypoints.size() > 1) {
                throw new IllegalArgumentException(
                        "Metadata schema " + Constants.METADATA_SCHEMA + " supports at most one entrypoint"
                );
            }
            if (!clientEntrypoints.isEmpty()
                    || !serverEntrypoints.isEmpty()
                    || !clientMixins.isEmpty()
                    || !serverMixins.isEmpty()) {
                throw new IllegalArgumentException(
                        "Side-specific entrypoints and mixins require metadata schema "
                                + Constants.METADATA_SCHEMA_2
                );
            }
        }
    }

    /**
     * Returns the legacy singular entrypoint.
     * <p>
     * The value is the first main entrypoint declared by the metadata, or an empty string when no main entrypoint
     * exists. Schema {@code 2} may declare additional main, client, or server entrypoints; use
     * {@link #entrypointsFor(Environment)} to obtain the effective list.
     *
     * @return first main entrypoint class name, or an empty string
     */
    public String entrypoint() {
        return mainEntrypoints.isEmpty() ? "" : mainEntrypoints.get(0);
    }

    /**
     * Resolves the effective entrypoint list for an active runtime environment.
     * <p>
     * Main entrypoints are always included first, in declaration order. Client entrypoints are appended when the active
     * environment is {@link Environment#CLIENT}, and server entrypoints are appended when it is
     * {@link Environment#SERVER}. {@link Environment#BOTH} and {@link Environment#AUTO} select no concrete side, so
     * only main entrypoints are returned for them. Duplicates are removed by first occurrence, with main declarations
     * taking precedence over side declarations.
     * <p>
     * This method does not apply the plugin's own {@link #environment()} constraint; callers should filter plugins by
     * that constraint before resolving entrypoints.
     *
     * @param activeEnvironment concrete runtime environment, cannot be {@code null}
     * @return unmodifiable effective entrypoint list
     * @throws NullPointerException if {@code activeEnvironment} is {@code null}
     */
    public List<String> entrypointsFor(Environment activeEnvironment) {
        Objects.requireNonNull(activeEnvironment, "Active environment cannot be null");
        return switch (activeEnvironment) {
            case CLIENT -> mergeDistinct(mainEntrypoints, clientEntrypoints);
            case SERVER -> mergeDistinct(mainEntrypoints, serverEntrypoints);
            case BOTH, AUTO -> List.copyOf(mainEntrypoints);
        };
    }

    /**
     * Resolves the effective mixin list for an active runtime environment.
     * <p>
     * Common mixins are always included first, in declaration order. Client mixins are appended when the active
     * environment is {@link Environment#CLIENT}, and server mixins are appended when it is
     * {@link Environment#SERVER}. {@link Environment#BOTH} and {@link Environment#AUTO} select no concrete side, so
     * only common mixins are returned for them. Duplicates are removed by first occurrence, with common declarations
     * taking precedence over side declarations.
     * <p>
     * This method does not apply the plugin's own {@link #environment()} constraint; callers should filter plugins by
     * that constraint before resolving mixins.
     *
     * @param activeEnvironment concrete runtime environment, cannot be {@code null}
     * @return unmodifiable effective mixin list
     * @throws NullPointerException if {@code activeEnvironment} is {@code null}
     */
    public List<String> mixinsFor(Environment activeEnvironment) {
        Objects.requireNonNull(activeEnvironment, "Active environment cannot be null");
        return switch (activeEnvironment) {
            case CLIENT -> mergeDistinct(mixins, clientMixins);
            case SERVER -> mergeDistinct(mixins, serverMixins);
            case BOTH, AUTO -> List.copyOf(mixins);
        };
    }

    /**
     * Creates an immutable list with trimmed, non-blank string values.
     *
     * @param values source values, may be {@code null}
     * @return immutable normalized list
     */
    private static List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }

        List<String> normalized = new ArrayList<>(values.size());
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.strip();
            if (!trimmed.isEmpty()) {
                normalized.add(trimmed);
            }
        }
        return List.copyOf(normalized);
    }

    /**
     * Creates an immutable list of single-line display values with blank entries removed.
     *
     * @param values source values, may be {@code null}
     * @return immutable sanitized display-value list
     */
    private static List<String> normalizeDisplayList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }

        List<String> normalized = new ArrayList<>(values.size());
        for (String value : values) {
            String sanitized = DisplayText.sanitizeSingleLine(value);
            if (!sanitized.isEmpty()) {
                normalized.add(sanitized);
            }
        }
        return List.copyOf(normalized);
    }

    /**
     * Creates an immutable list of plugin identifiers with trimmed values.
     *
     * @param values        source values, may be {@code null}
     * @param field         human-readable field name used in exception messages
     * @param allowWildcard whether the special {@code "*"} value is accepted
     * @return immutable normalized identifier list
     * @throws IllegalArgumentException if an identifier is invalid
     */
    private static List<String> normalizeIdentifierList(List<String> values, String field, boolean allowWildcard) {
        List<String> normalized = normalizeList(values);
        for (String value : normalized) {
            if (allowWildcard && "*".equals(value)) {
                continue;
            }
            PluginIdentifiers.requireValid(value, field);
        }
        return normalized;
    }

    /**
     * Creates an immutable list of fully qualified Java class names.
     *
     * @param values source values, may be {@code null}
     * @param field  human-readable field name used in exception messages
     * @return immutable normalized class-name list
     * @throws IllegalArgumentException if a class name is invalid
     */
    private static List<String> normalizeJavaNames(List<String> values, String field) {
        for (String value : values) {
            if (!PluginIdentifiers.isValidJavaName(value)) {
                throw new IllegalArgumentException(
                        field + " value [" + value + "] is not a valid Java class name"
                );
            }
        }
        return values;
    }

    /**
     * Creates an immutable dependency map with trimmed and validated identifiers.
     *
     * @param values source dependency map, may be {@code null}
     * @return immutable normalized dependency map
     * @throws NullPointerException     if a dependency identifier or constraint is {@code null}
     * @throws IllegalArgumentException if a dependency identifier or constraint is blank or invalid, or if
     *                                  normalized dependency identifiers collide
     */
    private static Map<String, String> normalizeDependencies(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }

        Map<String, String> normalized = new LinkedHashMap<>(values.size());
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String dependencyId = Objects.requireNonNull(
                    entry.getKey(), "Dependency identifier cannot be null"
            ).strip();
            String constraint = Objects.requireNonNull(
                    entry.getValue(), "Dependency constraint cannot be null"
            ).strip();
            PluginIdentifiers.requireValid(dependencyId, "Dependency identifier");
            if (constraint.isEmpty()) {
                throw new IllegalArgumentException(
                        "Dependency [" + dependencyId + "] cannot have a blank version constraint"
                );
            }
            if (!VersionValidation.isValidConstraint(constraint)) {
                throw new IllegalArgumentException(
                        "Dependency [" + dependencyId + "] has invalid version constraint [" + constraint + "]"
                );
            }
            if (normalized.putIfAbsent(dependencyId, constraint) != null) {
                throw new IllegalArgumentException(
                        "Duplicate dependency identifier [" + dependencyId + "]"
                );
            }
        }
        return Map.copyOf(normalized);
    }

    /**
     * Concatenates two immutable lists while removing duplicates by first occurrence.
     *
     * @param primary   declarations that take precedence
     * @param secondary declarations appended after the primary list
     * @return unmodifiable merged list
     */
    private static List<String> mergeDistinct(List<String> primary, List<String> secondary) {
        List<String> merged = new ArrayList<>(primary.size() + secondary.size());
        Set<String> seen = new HashSet<>();
        for (String value : primary) {
            if (seen.add(value)) {
                merged.add(value);
            }
        }
        for (String value : secondary) {
            if (seen.add(value)) {
                merged.add(value);
            }
        }
        return List.copyOf(merged);
    }

    /**
     * Fluent Builder for constructing immutable {@link Metadata} instances.
     */
    public static final class Builder {

        /**
         * Constructs an empty metadata builder with default values.
         */
        public Builder() {
        }

        private int schema = Constants.METADATA_SCHEMA;
        private String name;
        private String description = "";
        private String id;
        private String version;
        private Environment environment = Environment.BOTH;
        private final List<String> authors = new ArrayList<>();
        private String license = "UNLICENSED";
        private final List<String> contacts = new ArrayList<>();
        private final Map<String, String> dependencies = new HashMap<>();
        private final List<String> loadBefore = new ArrayList<>();
        private final List<String> loadAfter = new ArrayList<>();
        private final List<String> mainEntrypoints = new ArrayList<>();
        private final List<String> mixins = new ArrayList<>();
        private final List<String> conflicts = new ArrayList<>();
        private final List<String> clientEntrypoints = new ArrayList<>();
        private final List<String> serverEntrypoints = new ArrayList<>();
        private final List<String> clientMixins = new ArrayList<>();
        private final List<String> serverMixins = new ArrayList<>();

        /**
         * Sets the schema version.
         *
         * @param schema specification version number
         * @return this builder instance
         */
        public Builder schema(int schema) {
            this.schema = schema;
            return this;
        }

        /**
         * Sets the human-readable display name.
         *
         * @param name plugin display name
         * @return this builder instance
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets the plugin description.
         *
         * @param description summary description
         * @return this builder instance
         */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * Sets the unique plugin identifier.
         *
         * @param id plugin identifier
         * @return this builder instance
         */
        public Builder id(String id) {
            this.id = id;
            return this;
        }

        /**
         * Sets the semantic version string.
         *
         * @param version semantic version string
         * @return this builder instance
         */
        public Builder version(String version) {
            this.version = version;
            return this;
        }

        /**
         * Sets the execution environment constraint.
         *
         * @param environment target environment constraint
         * @return this builder instance
         */
        public Builder environment(Environment environment) {
            this.environment = Objects.requireNonNullElse(environment, Environment.BOTH);
            return this;
        }

        /**
         * Appends a list of author names.
         *
         * @param authors list of authors
         * @return this builder instance
         */
        public Builder authors(List<String> authors) {
            if (authors != null) {
                this.authors.addAll(authors);
            }
            return this;
        }

        /**
         * Appends multiple author names.
         *
         * @param authors array of author names
         * @return this builder instance
         */
        public Builder authors(String... authors) {
            if (authors != null) {
                this.authors.addAll(Arrays.asList(authors));
            }
            return this;
        }

        /**
         * Appends a single author name.
         *
         * @param author author name
         * @return this builder instance
         */
        public Builder addAuthor(String author) {
            if (author != null && !author.isBlank()) {
                this.authors.add(author);
            }
            return this;
        }

        /**
         * Sets the license identifier.
         *
         * @param license license descriptor
         * @return this builder instance
         */
        public Builder license(String license) {
            this.license = license;
            return this;
        }

        /**
         * Appends a list of contact endpoints.
         *
         * @param contacts list of contact URLs or strings
         * @return this builder instance
         */
        public Builder contacts(List<String> contacts) {
            if (contacts != null) {
                this.contacts.addAll(contacts);
            }
            return this;
        }

        /**
         * Appends multiple contact endpoints.
         *
         * @param contacts array of contact strings
         * @return this builder instance
         */
        public Builder contacts(String... contacts) {
            if (contacts != null) {
                this.contacts.addAll(Arrays.asList(contacts));
            }
            return this;
        }

        /**
         * Appends a single contact endpoint.
         *
         * @param contact contact URL or handle
         * @return this builder instance
         */
        public Builder addContact(String contact) {
            if (contact != null && !contact.isBlank()) {
                this.contacts.add(contact);
            }
            return this;
        }

        /**
         * Populates the dependencies map.
         *
         * @param dependencies map of dependency plugin IDs to SemVer constraint ranges
         * @return this builder instance
         */
        public Builder dependencies(Map<String, String> dependencies) {
            if (dependencies != null) {
                this.dependencies.putAll(dependencies);
            }
            return this;
        }

        /**
         * Appends a single plugin dependency constraint.
         *
         * @param id                target plugin ID
         * @param versionConstraint SemVer constraint expression (e.g., {@code ">=1.0.0"})
         * @return this builder instance
         */
        public Builder addDependency(String id, String versionConstraint) {
            if (id != null && !id.isBlank() && versionConstraint != null && !versionConstraint.isBlank()) {
                this.dependencies.put(id, versionConstraint);
            }
            return this;
        }

        /**
         * Appends a list of plugin IDs that must load after this plugin.
         *
         * @param ids list of target plugin IDs
         * @return this builder instance
         */
        public Builder loadBefore(List<String> ids) {
            if (ids != null) {
                this.loadBefore.addAll(ids);
            }
            return this;
        }

        /**
         * Appends multiple plugin IDs that must load after this plugin.
         *
         * @param ids array of target plugin IDs
         * @return this builder instance
         */
        public Builder loadBefore(String... ids) {
            if (ids != null) {
                this.loadBefore.addAll(Arrays.asList(ids));
            }
            return this;
        }

        /**
         * Appends a single plugin ID that must load after this plugin.
         *
         * @param id target plugin ID
         * @return this builder instance
         */
        public Builder addLoadBefore(String id) {
            if (id != null && !id.isBlank()) {
                this.loadBefore.add(id);
            }
            return this;
        }

        /**
         * Appends a list of plugin IDs that must load before this plugin.
         *
         * @param ids list of prerequisite plugin IDs
         * @return this builder instance
         */
        public Builder loadAfter(List<String> ids) {
            if (ids != null) {
                this.loadAfter.addAll(ids);
            }
            return this;
        }

        /**
         * Appends multiple plugin IDs that must load before this plugin.
         *
         * @param ids array of prerequisite plugin IDs
         * @return this builder instance
         */
        public Builder loadAfter(String... ids) {
            if (ids != null) {
                this.loadAfter.addAll(Arrays.asList(ids));
            }
            return this;
        }

        /**
         * Appends a single plugin ID that must load before this plugin.
         *
         * @param id prerequisite plugin ID
         * @return this builder instance
         */
        public Builder addLoadAfter(String id) {
            if (id != null && !id.isBlank()) {
                this.loadAfter.add(id);
            }
            return this;
        }

        /**
         * Sets the singular main plugin entrypoint, replacing any main entrypoints added earlier.
         * <p>
         * A {@code null} or blank value clears the main entrypoint list. This method preserves the legacy schema-1
         * builder behavior; use {@link #mainEntrypoints(List)} to declare several main entrypoints.
         *
         * @param entrypoint binary name of the entrypoint class, or {@code null} for none
         * @return this builder instance
         */
        public Builder entrypoint(String entrypoint) {
            this.mainEntrypoints.clear();
            if (entrypoint != null) {
                this.mainEntrypoints.add(entrypoint);
            }
            return this;
        }

        /**
         * Appends main entrypoint class names that apply to every environment.
         *
         * @param entrypoints list of fully qualified entrypoint class names
         * @return this builder instance
         */
        public Builder mainEntrypoints(List<String> entrypoints) {
            if (entrypoints != null) {
                this.mainEntrypoints.addAll(entrypoints);
            }
            return this;
        }

        /**
         * Appends client-only entrypoint class names.
         *
         * @param entrypoints list of fully qualified entrypoint class names
         * @return this builder instance
         */
        public Builder clientEntrypoints(List<String> entrypoints) {
            if (entrypoints != null) {
                this.clientEntrypoints.addAll(entrypoints);
            }
            return this;
        }

        /**
         * Appends server-only entrypoint class names.
         *
         * @param entrypoints list of fully qualified entrypoint class names
         * @return this builder instance
         */
        public Builder serverEntrypoints(List<String> entrypoints) {
            if (entrypoints != null) {
                this.serverEntrypoints.addAll(entrypoints);
            }
            return this;
        }

        /**
         * Appends common fully qualified mixin class names that apply to every environment.
         * <p>
         * For schema {@code 1} this is the complete flat mixin list.
         *
         * @param mixins list of mixin class names
         * @return this builder instance
         */
        public Builder mixins(List<String> mixins) {
            if (mixins != null) {
                this.mixins.addAll(mixins);
            }
            return this;
        }

        /**
         * Appends multiple common fully qualified mixin class names.
         *
         * @param mixins array of mixin class names
         * @return this builder instance
         */
        public Builder mixins(String... mixins) {
            if (mixins != null) {
                this.mixins.addAll(Arrays.asList(mixins));
            }
            return this;
        }

        /**
         * Appends a single common fully qualified mixin class name.
         *
         * @param mixin mixin class name
         * @return this builder instance
         */
        public Builder addMixin(String mixin) {
            if (mixin != null && !mixin.isBlank()) {
                this.mixins.add(mixin);
            }
            return this;
        }

        /**
         * Appends client-only fully qualified mixin class names.
         *
         * @param mixins list of mixin class names
         * @return this builder instance
         */
        public Builder clientMixins(List<String> mixins) {
            if (mixins != null) {
                this.clientMixins.addAll(mixins);
            }
            return this;
        }

        /**
         * Appends server-only fully qualified mixin class names.
         *
         * @param mixins list of mixin class names
         * @return this builder instance
         */
        public Builder serverMixins(List<String> mixins) {
            if (mixins != null) {
                this.serverMixins.addAll(mixins);
            }
            return this;
        }

        /**
         * Appends a list of plugin identifiers that are incompatible with this plugin.
         *
         * @param conflicts list of conflicting plugin identifiers
         * @return this builder instance
         */
        public Builder conflicts(List<String> conflicts) {
            if (conflicts != null) {
                this.conflicts.addAll(conflicts);
            }
            return this;
        }

        /**
         * Appends multiple plugin identifiers that are incompatible with this plugin.
         *
         * @param conflicts array of conflicting plugin identifiers
         * @return this builder instance
         */
        public Builder conflicts(String... conflicts) {
            if (conflicts != null) {
                this.conflicts.addAll(Arrays.asList(conflicts));
            }
            return this;
        }

        /**
         * Appends a single plugin identifier that is incompatible with this plugin.
         *
         * @param conflict conflicting plugin identifier
         * @return this builder instance
         */
        public Builder addConflict(String conflict) {
            if (conflict != null && !conflict.isBlank()) {
                this.conflicts.add(conflict);
            }
            return this;
        }

        /**
         * Builds and validates the resulting {@link Metadata} record.
         *
         * @return validated immutable {@link Metadata} instance
         * @throws NullPointerException     if {@code id}, {@code name}, {@code version}, or a dependency key or value
         *                                  is null
         * @throws IllegalArgumentException if domain constraints or mandatory fields are violated, or if side-specific
         *                                  declarations are used with schema {@code 1}, or if normalized dependency
         *                                  identifiers collide
         */
        public Metadata build() {
            return new Metadata(
                    schema,
                    name,
                    description,
                    id,
                    version,
                    environment,
                    authors,
                    license,
                    contacts,
                    dependencies,
                    loadBefore,
                    loadAfter,
                    mainEntrypoints,
                    mixins,
                    conflicts,
                    clientEntrypoints,
                    serverEntrypoints,
                    clientMixins,
                    serverMixins
            );
        }
    }
}
