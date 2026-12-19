package com.avrix.core;

import com.avrix.plugins.PluginManifestParser;
import com.avrix.api.GameProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Comprehensive unit test suite for {@link Metadata} record, builder, and deserialization routines.
 */
@DisplayName("Metadata Unit Tests")
class MetadataTest {

    private static final int SCHEMA = Constants.METADATA_SCHEMA;
    private final PluginManifestParser manifestParser = new PluginManifestParser();

    @Nested
    @DisplayName("Constructor & Immutability Tests")
    class ConstructorTests {

        @Test
        @DisplayName("Should create instance and retain exact values including load orders")
        void shouldCreateInstance() {
            var dependencies = Map.of("core-plugin", ">=1.0.0");
            var authors = List.of("Author One", "Author Two");
            var contacts = List.of("dev@example.com");
            var mixins = List.of("com.example.mixins.CoreMixin");
            var loadBefore = List.of("ui-plugin", "audio-plugin");
            var loadAfter = List.of("network-engine");
            var conflicts = List.of("legacy-plugin");

            var meta = new Metadata(
                    SCHEMA,
                    "Test Plugin",
                    "A test plugin description",
                    "test-plugin",
                    "1.2.3",
                    Environment.SERVER,
                    authors,
                    "MIT",
                    contacts,
                    dependencies,
                    loadBefore,
                    loadAfter,
                    "com.example.PluginMain",
                    mixins,
                    conflicts
            );

            assertThat(meta.schema()).isEqualTo(SCHEMA);
            assertThat(meta.name()).isEqualTo("Test Plugin");
            assertThat(meta.description()).isEqualTo("A test plugin description");
            assertThat(meta.id()).isEqualTo("test-plugin");
            assertThat(meta.version()).isEqualTo("1.2.3");
            assertThat(meta.environment()).isEqualTo(Environment.SERVER);
            assertThat(meta.authors()).containsExactly("Author One", "Author Two");
            assertThat(meta.license()).isEqualTo("MIT");
            assertThat(meta.contacts()).containsExactly("dev@example.com");
            assertThat(meta.dependencies()).containsEntry("core-plugin", ">=1.0.0");
            assertThat(meta.loadBefore()).containsExactly("ui-plugin", "audio-plugin");
            assertThat(meta.loadAfter()).containsExactly("network-engine");
            assertThat(meta.entrypoint()).isEqualTo("com.example.PluginMain");
            assertThat(meta.mixins()).containsExactly("com.example.mixins.CoreMixin");
            assertThat(meta.conflicts()).containsExactly("legacy-plugin");
        }

        @Test
        @DisplayName("Should return strictly unmodifiable collections for all collection properties")
        void shouldReturnUnmodifiableCollections() {
            var meta = new Metadata(
                    SCHEMA,
                    "Name",
                    "Desc",
                    "plugin-id",
                    "1.0.0",
                    Environment.BOTH,
                    List.of("Author"),
                    "MIT",
                    List.of("contact@example.com"),
                    Map.of("dep", "1.0.0"),
                    List.of("target-after-me"),
                    List.of("target-before-me"),
                    "com.example.Main",
                    List.of("com.example.mixin.ExampleMixin"),
                    List.of("conflicting-plugin")
            );

            assertThatThrownBy(() -> meta.authors().add("Unauthorized"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.contacts().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.dependencies().put("key", "val"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.loadBefore().add("another-plugin"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.loadAfter().remove(0))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.mixins().remove(0))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.conflicts().add("another-conflict"))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("Should fallback to defaults when nullable collections and optional values are provided")
        void shouldHandleNullCollectionArgumentsInConstructor() {
            var meta = new Metadata(
                    SCHEMA,
                    "Name",
                    null,
                    "plugin-id",
                    "1.0.0",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
            );

            assertThat(meta.environment()).isEqualTo(Environment.BOTH);
            assertThat(meta.description()).isEmpty();
            assertThat(meta.license()).isEqualTo("UNLICENSED");
            assertThat(meta.entrypoint()).isEmpty();
            assertThat(meta.authors()).isEmpty();
            assertThat(meta.contacts()).isEmpty();
            assertThat(meta.dependencies()).isEmpty();
            assertThat(meta.loadBefore()).isEmpty();
            assertThat(meta.loadAfter()).isEmpty();
            assertThat(meta.mixins()).isEmpty();
            assertThat(meta.conflicts()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Value Normalization Tests")
    class NormalizationTests {

        @Test
        @DisplayName("Should trim scalar fields, list entries, and dependency keys/constraints")
        void shouldTrimValues() {
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("  padded-id  ")
                    .name("  Padded Name  ")
                    .version("  1.0.0  ")
                    .description("  Description  ")
                    .license("  MIT  ")
                    .entrypoint("  com.example.Main  ")
                    .authors(List.of("  Author  "))
                    .contacts(List.of("  https://example.com  "))
                    .loadBefore(List.of("  dependent  "))
                    .loadAfter(List.of("  dependency  "))
                    .mixins(List.of("  com.example.Mixin  "))
                    .conflicts(List.of("  legacy-plugin  "))
                    .addDependency("  core-lib  ", "  >=1.0.0  ")
                    .build();

            assertThat(meta.id()).isEqualTo("padded-id");
            assertThat(meta.name()).isEqualTo("Padded Name");
            assertThat(meta.version()).isEqualTo("1.0.0");
            assertThat(meta.description()).isEqualTo("Description");
            assertThat(meta.license()).isEqualTo("MIT");
            assertThat(meta.entrypoint()).isEqualTo("com.example.Main");
            assertThat(meta.authors()).containsExactly("Author");
            assertThat(meta.contacts()).containsExactly("https://example.com");
            assertThat(meta.loadBefore()).containsExactly("dependent");
            assertThat(meta.loadAfter()).containsExactly("dependency");
            assertThat(meta.mixins()).containsExactly("com.example.Mixin");
            assertThat(meta.conflicts()).containsExactly("legacy-plugin");
            assertThat(meta.dependencies()).containsEntry("core-lib", ">=1.0.0");
        }

        @Test
        @DisplayName("Should reject identifiers containing internal whitespace")
        void shouldRejectIdentifierWithInternalWhitespace() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("bad id")
                    .name("Name")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Plugin 'id' cannot contain whitespace");
        }

        @Test
        @DisplayName("Should enforce the canonical identifier pattern for plugin IDs")
        void shouldRejectNonCanonicalIdentifier() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("UppercasePlugin")
                    .name("Name")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must match identifier pattern");
        }

        @Test
        @DisplayName("Should validate plugin versions, entrypoints, mixins, and dependency identifiers")
        void shouldValidateStructuredFields() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("version-plugin")
                    .name("Name")
                    .version("not-a-version")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid plugin version");

            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("entrypoint-plugin")
                    .name("Name")
                    .version("1.0.0")
                    .entrypoint("com.example..Main")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("entrypoint")
                    .hasMessageContaining("not a valid Java class name");

            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("mixin-plugin")
                    .name("Name")
                    .version("1.0.0")
                    .addMixin("not a class name")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("mixin")
                    .hasMessageContaining("not a valid Java class name");

            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("dependency-plugin")
                    .name("Name")
                    .version("1.0.0")
                    .addDependency("BadDependency", ">=1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Dependency identifier")
                    .hasMessageContaining("must match identifier pattern");

            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("dependency-plugin")
                    .name("Name")
                    .version("1.0.0")
                    .addDependency("core-lib", "not-a-range")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Dependency [core-lib] has invalid version constraint");
        }

        @Test
        void shouldRejectInvalidConstraintInDependencyMap() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("consumer")
                    .name("Consumer")
                    .version("1.0.0")
                    .dependencies(Map.of("provider", "not-a-valid-range"))
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Dependency [provider] has invalid version constraint");
        }
    }

    @Nested
    @DisplayName("Display Sanitization Tests")
    class DisplaySanitizationTests {

        @Test
        @DisplayName("Should sanitize name, license, authors, contacts, and description")
        void shouldSanitizeDisplayFields() {
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("display-plugin")
                    .version("1.0.0")
                    .name(" \u0000Evil\nName\u202E ")
                    .description("  First\r\nSecond\u0000Third\u001B  ")
                    .authors(List.of(" A\nB ", "\tC\u0000D\t", "\u0000\u001B"))
                    .contacts(List.of(" https://example.com\n?q=1 ", "\u202E"))
                    .license(" \u0000MIT\n2.0 ")
                    .build();

            assertThat(meta.name()).isEqualTo("Evil Name");
            assertThat(meta.description()).isEqualTo("First\nSecond Third");
            assertThat(meta.authors()).containsExactly("A B", "C D");
            assertThat(meta.contacts()).containsExactly("https://example.com ?q=1");
            assertThat(meta.license()).isEqualTo("MIT 2.0");
        }

        @Test
        @DisplayName("Should leave identity fields byte-for-byte unchanged")
        void shouldNotChangeIdentityFields() {
            var dependencies = Map.of("core-lib", ">=1.0.0");
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("identity-plugin")
                    .version("1.2.3")
                    .name("Name\u0000")
                    .description("Description\u001B")
                    .authors(List.of("Author\nName"))
                    .contacts(List.of("contact\u0000value"))
                    .license("\u0000")
                    .entrypoint("com.example.IdentityMain")
                    .mixins("com.example.IdentityMixin")
                    .loadBefore("after-me")
                    .loadAfter("before-me")
                    .dependencies(dependencies)
                    .build();

            assertThat(meta.name()).isEqualTo("Name");
            assertThat(meta.id()).isEqualTo("identity-plugin");
            assertThat(meta.version()).isEqualTo("1.2.3");
            assertThat(meta.entrypoint()).isEqualTo("com.example.IdentityMain");
            assertThat(meta.mixins()).containsExactly("com.example.IdentityMixin");
            assertThat(meta.loadBefore()).containsExactly("after-me");
            assertThat(meta.loadAfter()).containsExactly("before-me");
            assertThat(meta.dependencies()).isEqualTo(dependencies);
            assertThat(meta.license()).isEqualTo("UNLICENSED");
        }

        @Test
        @DisplayName("Should reject a name that is blank after sanitization")
        void shouldRejectNameWithOnlyControlCharacters() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("control-name")
                    .version("1.0.0")
                    .name("\u0000\u001B\u202E")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Plugin 'name' cannot be blank");
        }
    }

    @Nested
    @DisplayName("Builder Tests")
    class BuilderTests {

        @Test
        @DisplayName("Should construct valid metadata with minimal required fields and fallback defaults")
        void shouldBuildWithMinimalFields() {
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("minimal-id")
                    .name("Minimal Plugin")
                    .version("0.1.0")
                    .build();

            assertThat(meta.id()).isEqualTo("minimal-id");
            assertThat(meta.name()).isEqualTo("Minimal Plugin");
            assertThat(meta.version()).isEqualTo("0.1.0");
            assertThat(meta.environment()).isEqualTo(Environment.BOTH);
            assertThat(meta.description()).isEmpty();
            assertThat(meta.license()).isEqualTo("UNLICENSED");
            assertThat(meta.entrypoint()).isEmpty();
            assertThat(meta.authors()).isEmpty();
            assertThat(meta.contacts()).isEmpty();
            assertThat(meta.dependencies()).isEmpty();
            assertThat(meta.loadBefore()).isEmpty();
            assertThat(meta.loadAfter()).isEmpty();
            assertThat(meta.mixins()).isEmpty();
            assertThat(meta.conflicts()).isEmpty();
        }

        @Test
        @DisplayName("Should fail on unsupported metadata schema version")
        void shouldFailOnWrongSchema() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(999)
                    .id("plugin-id")
                    .name("Plugin Name")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported metadata schema version");
        }

        @Test
        @DisplayName("Should fail on missing or blank required fields")
        void shouldFailOnMissingFields() {
            // Missing ID (null)
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .name("Name")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Plugin 'id' cannot be null");

            // Blank ID
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("   ")
                    .name("Name")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Plugin 'id' cannot be blank");

            // Missing Name (null)
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("valid-id")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Plugin 'name' cannot be null");

            // Blank Name
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("valid-id")
                    .name("   ")
                    .version("1.0.0")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Plugin 'name' cannot be blank");

            // Missing Version (null)
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("valid-id")
                    .name("Valid Name")
                    .build())
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Plugin 'version' cannot be null");

            // Blank Version
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("valid-id")
                    .name("Valid Name")
                    .version("   ")
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Plugin 'version' cannot be blank");
        }

        @Test
        @DisplayName("Should defensively copy collections passed to builder")
        void shouldDefensivelyCopyCollections() {
            var mutableAuthors = new ArrayList<>(List.of("Original Author"));
            var mutableDependencies = new HashMap<>(Map.of("dep-a", "1.0.0"));
            var mutableLoadBefore = new ArrayList<>(List.of("plugin-b"));
            var mutableLoadAfter = new ArrayList<>(List.of("plugin-a"));
            var mutableConflicts = new ArrayList<>(List.of("legacy-plugin"));

            var builder = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("defensive-id")
                    .name("Defensive Name")
                    .version("1.0.0")
                    .authors(mutableAuthors)
                    .dependencies(mutableDependencies)
                    .loadBefore(mutableLoadBefore)
                    .loadAfter(mutableLoadAfter)
                    .conflicts(mutableConflicts);

            mutableAuthors.add("Intruder");
            mutableDependencies.put("malicious-dep", "6.6.6");
            mutableLoadBefore.add("malicious-before");
            mutableLoadAfter.add("malicious-after");
            mutableConflicts.add("malicious-conflict");

            var meta = builder.build();

            assertThat(meta.authors()).containsExactly("Original Author");
            assertThat(meta.dependencies()).doesNotContainKey("malicious-dep");
            assertThat(meta.loadBefore()).containsExactly("plugin-b");
            assertThat(meta.loadAfter()).containsExactly("plugin-a");
            assertThat(meta.conflicts()).containsExactly("legacy-plugin");
        }

        @Test
        @DisplayName("Should support fluent varargs and single-element addition for all collections")
        void shouldSupportConvenienceMethods() {
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("convenience-id")
                    .name("Convenience Name")
                    .version("1.0.0")
                    .authors("Author A", "Author B")
                    .addAuthor("Author C")
                    .contacts("contact1@example.com")
                    .addContact("contact2@example.com")
                    .addDependency("lib-core", ">=2.0.0")
                    .addDependency("lib-ext", "^1.0.0")
                    .loadBefore("plugin-x", "plugin-y")
                    .addLoadBefore("plugin-z")
                    .loadAfter("core-engine", "auth-service")
                    .addLoadAfter("logger-service")
                    .mixins("com.example.mixin.MixinA", "com.example.mixin.MixinB")
                    .addMixin("com.example.mixin.MixinC")
                    .conflicts("legacy-plugin", "old-api")
                    .addConflict("broken-mod")
                    .build();

            assertThat(meta.authors()).containsExactly("Author A", "Author B", "Author C");
            assertThat(meta.contacts()).containsExactly("contact1@example.com", "contact2@example.com");
            assertThat(meta.dependencies())
                    .containsEntry("lib-core", ">=2.0.0")
                    .containsEntry("lib-ext", "^1.0.0");
            assertThat(meta.loadBefore()).containsExactly("plugin-x", "plugin-y", "plugin-z");
            assertThat(meta.loadAfter()).containsExactly("core-engine", "auth-service", "logger-service");
            assertThat(meta.mixins()).containsExactly(
                    "com.example.mixin.MixinA",
                    "com.example.mixin.MixinB",
                    "com.example.mixin.MixinC"
            );
            assertThat(meta.conflicts()).containsExactly("legacy-plugin", "old-api", "broken-mod");
        }

        @Test
        @DisplayName("Should ignore null or blank items in single-element and varargs builder methods")
        void shouldIgnoreInvalidConvenienceInputs() {
            var meta = new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("safe-id")
                    .name("Safe Name")
                    .version("1.0.0")
                    .authors((String[]) null)
                    .addAuthor(null)
                    .addAuthor("   ")
                    .contacts((String[]) null)
                    .addContact(null)
                    .addContact("   ")
                    .addDependency(null, ">=1.0")
                    .addDependency("dep", null)
                    .addDependency("   ", "1.0")
                    .loadBefore((String[]) null)
                    .addLoadBefore(null)
                    .addLoadBefore("   ")
                    .loadAfter((String[]) null)
                    .addLoadAfter(null)
                    .addLoadAfter("   ")
                    .mixins((String[]) null)
                    .addMixin(null)
                    .addMixin("   ")
                    .conflicts((String[]) null)
                    .addConflict(null)
                    .addConflict("   ")
                    .build();

            assertThat(meta.authors()).isEmpty();
            assertThat(meta.contacts()).isEmpty();
            assertThat(meta.dependencies()).isEmpty();
            assertThat(meta.loadBefore()).isEmpty();
            assertThat(meta.loadAfter()).isEmpty();
            assertThat(meta.mixins()).isEmpty();
            assertThat(meta.conflicts()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Side-Aware Resolution Tests")
    class SideAwareResolutionTests {

        @Test
        @DisplayName("Should resolve main and active-side declarations in declaration order without duplicates")
        void shouldResolveDeclarationsForEachEnvironment() {
            var meta = new Metadata.Builder()
                    .schema(Constants.METADATA_SCHEMA_2)
                    .id("side-plugin")
                    .name("Side Plugin")
                    .version("1.0.0")
                    .mainEntrypoints(List.of("com.example.Main", "com.example.Second"))
                    .clientEntrypoints(List.of("com.example.Client", "com.example.Main"))
                    .serverEntrypoints(List.of("com.example.Server"))
                    .mixins(List.of("com.example.mixins.Common", "com.example.mixins.Overlap"))
                    .clientMixins(List.of("com.example.mixins.Overlap", "com.example.mixins.ClientExtra"))
                    .serverMixins(List.of("com.example.mixins.Server"))
                    .build();

            assertThat(meta.entrypoint()).isEqualTo("com.example.Main");
            assertThat(meta.mainEntrypoints()).containsExactly("com.example.Main", "com.example.Second");
            assertThat(meta.clientEntrypoints()).containsExactly("com.example.Client", "com.example.Main");
            assertThat(meta.serverEntrypoints()).containsExactly("com.example.Server");
            assertThat(meta.mixins()).containsExactly("com.example.mixins.Common", "com.example.mixins.Overlap");
            assertThat(meta.clientMixins())
                    .containsExactly("com.example.mixins.Overlap", "com.example.mixins.ClientExtra");
            assertThat(meta.serverMixins()).containsExactly("com.example.mixins.Server");

            assertThat(meta.entrypointsFor(Environment.CLIENT))
                    .containsExactly("com.example.Main", "com.example.Second", "com.example.Client");
            assertThat(meta.entrypointsFor(Environment.SERVER))
                    .containsExactly("com.example.Main", "com.example.Second", "com.example.Server");
            assertThat(meta.entrypointsFor(Environment.BOTH))
                    .containsExactly("com.example.Main", "com.example.Second");
            assertThat(meta.entrypointsFor(Environment.AUTO))
                    .containsExactly("com.example.Main", "com.example.Second");

            assertThat(meta.mixinsFor(Environment.CLIENT)).containsExactly(
                    "com.example.mixins.Common",
                    "com.example.mixins.Overlap",
                    "com.example.mixins.ClientExtra"
            );
            assertThat(meta.mixinsFor(Environment.SERVER)).containsExactly(
                    "com.example.mixins.Common",
                    "com.example.mixins.Overlap",
                    "com.example.mixins.Server"
            );
            assertThat(meta.mixinsFor(Environment.BOTH))
                    .containsExactly("com.example.mixins.Common", "com.example.mixins.Overlap");
            assertThat(meta.mixinsFor(Environment.AUTO))
                    .containsExactly("com.example.mixins.Common", "com.example.mixins.Overlap");
        }

        @Test
        @DisplayName("Should return unmodifiable side declaration lists")
        void shouldReturnUnmodifiableSideLists() {
            var meta = new Metadata.Builder()
                    .schema(Constants.METADATA_SCHEMA_2)
                    .id("immutable-side-plugin")
                    .name("Immutable Side Plugin")
                    .version("1.0.0")
                    .mainEntrypoints(List.of("com.example.Main"))
                    .clientEntrypoints(List.of("com.example.Client"))
                    .serverEntrypoints(List.of("com.example.Server"))
                    .mixins(List.of("com.example.mixins.Common"))
                    .clientMixins(List.of("com.example.mixins.Client"))
                    .serverMixins(List.of("com.example.mixins.Server"))
                    .build();

            assertThatThrownBy(() -> meta.mainEntrypoints().add("com.example.Extra"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.clientEntrypoints().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.serverEntrypoints().remove(0))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.clientMixins().add("com.example.mixins.Extra"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> meta.serverMixins().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("Should map the legacy singular entrypoint and flat mixins to main and common sections")
        void shouldMapLegacyConstructorToMainAndCommon() {
            var meta = new Metadata(
                    SCHEMA,
                    "Legacy Plugin",
                    "Legacy description",
                    "legacy-plugin",
                    "1.0.0",
                    Environment.BOTH,
                    List.of("Author"),
                    "MIT",
                    List.of("contact@example.com"),
                    Map.of(),
                    List.of(),
                    List.of(),
                    "com.example.LegacyMain",
                    List.of("com.example.mixins.LegacyMixin"),
                    List.of()
            );

            assertThat(meta.mainEntrypoints()).containsExactly("com.example.LegacyMain");
            assertThat(meta.entrypoint()).isEqualTo("com.example.LegacyMain");
            assertThat(meta.clientEntrypoints()).isEmpty();
            assertThat(meta.serverEntrypoints()).isEmpty();
            assertThat(meta.mixins()).containsExactly("com.example.mixins.LegacyMixin");
            assertThat(meta.clientMixins()).isEmpty();
            assertThat(meta.serverMixins()).isEmpty();
            assertThat(meta.entrypointsFor(Environment.CLIENT)).containsExactly("com.example.LegacyMain");
            assertThat(meta.mixinsFor(Environment.SERVER)).containsExactly("com.example.mixins.LegacyMixin");
        }

        @Test
        @DisplayName("Should reject side-specific declarations and multiple main entrypoints in schema 1")
        void shouldRejectSchema2DeclarationsInSchema1() {
            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("legacy-side-plugin")
                    .name("Legacy Side Plugin")
                    .version("1.0.0")
                    .clientEntrypoints(List.of("com.example.Client"))
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("require metadata schema " + Constants.METADATA_SCHEMA_2);

            assertThatThrownBy(() -> new Metadata.Builder()
                    .schema(SCHEMA)
                    .id("legacy-multiple-main")
                    .name("Legacy Multiple Main")
                    .version("1.0.0")
                    .mainEntrypoints(List.of("com.example.First", "com.example.Second"))
                    .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("at most one entrypoint");
        }

        @Test
        @DisplayName("Should let the singular builder entrypoint replace previously declared main entrypoints")
        void shouldReplaceMainEntrypointsWithSingularEntrypoint() {
            var meta = new Metadata.Builder()
                    .schema(Constants.METADATA_SCHEMA_2)
                    .id("replacement-plugin")
                    .name("Replacement Plugin")
                    .version("1.0.0")
                    .mainEntrypoints(List.of("com.example.First"))
                    .entrypoint("com.example.Replacement")
                    .build();

            assertThat(meta.mainEntrypoints()).containsExactly("com.example.Replacement");
            assertThat(meta.entrypoint()).isEqualTo("com.example.Replacement");
        }

        @Test
        @DisplayName("Should reject a null active environment during side resolution")
        void shouldRejectNullActiveEnvironment() {
            var meta = new Metadata.Builder()
                    .schema(Constants.METADATA_SCHEMA_2)
                    .id("null-environment-plugin")
                    .name("Null Environment Plugin")
                    .version("1.0.0")
                    .build();

            assertThatThrownBy(() -> meta.entrypointsFor(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Active environment cannot be null");
            assertThatThrownBy(() -> meta.mixinsFor(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Active environment cannot be null");
        }
    }

    @Nested
    @DisplayName("fromNode YAML Deserialization Tests")
    class FromNodeTests {

        private ConfigurationNode loadYamlNode(String yamlContent) throws IOException {
            var loader = YamlConfigurationLoader.builder()
                    .source(() -> new BufferedReader(new StringReader(yamlContent)))
                    .build();
            return loader.load();
        }

        @Test
        @DisplayName("Should parse complete metadata descriptor including load order rules from YAML structure")
        void shouldParseCompleteNode() throws IOException {
            var yaml = """
                    schema: %d
                    id: parsed-plugin
                    name: Parsed Plugin
                    description: Parsed from YAML
                    version: 2.5.1
                    environment: client
                    entrypoint: com.example.ParsedEntrypoint
                    license: Apache-2.0
                    authors:
                      - Dev One
                      - Dev Two
                    contacts:
                      - https://example.com
                      - mail@example.com
                    dependencies:
                      core-lib: ">=1.0.0"
                      optional-dep: "^2.3"
                    loadBefore:
                      - downstream-plugin
                    loadAfter:
                      - upstream-plugin
                      - base-runtime
                    mixins:
                      - com.example.mixins.ParsedMixin
                    """.formatted(SCHEMA);

            var node = loadYamlNode(yaml);
            var meta = manifestParser.fromNode(node);

            assertThat(meta.schema()).isEqualTo(SCHEMA);
            assertThat(meta.id()).isEqualTo("parsed-plugin");
            assertThat(meta.name()).isEqualTo("Parsed Plugin");
            assertThat(meta.description()).isEqualTo("Parsed from YAML");
            assertThat(meta.version()).isEqualTo("2.5.1");
            assertThat(meta.environment()).isEqualTo(Environment.CLIENT);
            assertThat(meta.entrypoint()).isEqualTo("com.example.ParsedEntrypoint");
            assertThat(meta.license()).isEqualTo("Apache-2.0");
            assertThat(meta.authors()).containsExactly("Dev One", "Dev Two");
            assertThat(meta.contacts()).containsExactly("https://example.com", "mail@example.com");
            assertThat(meta.dependencies())
                    .containsEntry("core-lib", ">=1.0.0")
                    .containsEntry("optional-dep", "^2.3");
            assertThat(meta.loadBefore()).containsExactly("downstream-plugin");
            assertThat(meta.loadAfter()).containsExactly("upstream-plugin", "base-runtime");
            assertThat(meta.mixins()).containsExactly("com.example.mixins.ParsedMixin");
        }

        @Test
        @DisplayName("Should resolve wildcard environment string to Environment.BOTH")
        void shouldHandleWildcardEnvironment() throws IOException {
            var yaml = """
                    schema: %d
                    id: wildcard-plugin
                    name: Wildcard
                    version: 1.0.0
                    environment: "*"
                    """.formatted(SCHEMA);

            var node = loadYamlNode(yaml);
            var meta = manifestParser.fromNode(node);

            assertThat(meta.environment()).isEqualTo(Environment.BOTH);
        }

        @Test
        @DisplayName("Should populate defaults for omitted optional fields and load order constraints")
        void shouldHandleMissingOptionalFields() throws IOException {
            var yaml = """
                    schema: %d
                    id: minimal-node
                    name: Minimal Node
                    version: 1.0.0
                    """.formatted(SCHEMA);

            var node = loadYamlNode(yaml);
            var meta = manifestParser.fromNode(node);

            assertThat(meta.id()).isEqualTo("minimal-node");
            assertThat(meta.environment()).isEqualTo(Environment.BOTH);
            assertThat(meta.description()).isEmpty();
            assertThat(meta.license()).isEqualTo("UNLICENSED");
            assertThat(meta.entrypoint()).isEmpty();
            assertThat(meta.authors()).isEmpty();
            assertThat(meta.contacts()).isEmpty();
            assertThat(meta.dependencies()).isEmpty();
            assertThat(meta.loadBefore()).isEmpty();
            assertThat(meta.loadAfter()).isEmpty();
            assertThat(meta.mixins()).isEmpty();
        }
    }

    @Nested
    @DisplayName("GameProvider Metadata Mapping Tests")
    class GameProviderMetadataTests {

        @Test
        @DisplayName("Should synthesize valid Metadata from active GameProvider")
        void shouldMapProviderFields() {
            var provider = new TestGameProvider(
                    "project-zomboid",
                    "Project Zomboid",
                    "42.20.2",
                    Environment.CLIENT,
                    "zombie.gameStates.MainScreenState",
                    List.of("The Indie Stone"),
                    "PROPRIETARY",
                    List.of("https://projectzomboid.com")
            );

            var meta = provider.getMetadata();

            assertThat(meta.schema()).isEqualTo(SCHEMA);
            assertThat(meta.id()).isEqualTo("project-zomboid");
            assertThat(meta.name()).isEqualTo("Project Zomboid");
            assertThat(meta.version()).isEqualTo("42.20.2");
            assertThat(meta.environment()).isEqualTo(Environment.CLIENT);
            assertThat(meta.entrypoint()).isEqualTo("zombie.gameStates.MainScreenState");
            assertThat(meta.authors()).containsExactly("The Indie Stone");
            assertThat(meta.license()).isEqualTo("PROPRIETARY");
            assertThat(meta.contacts()).containsExactly("https://projectzomboid.com");
            assertThat(meta.loadBefore()).isEmpty();
            assertThat(meta.loadAfter()).isEmpty();
        }

        @Test
        @DisplayName("Should resolve provider entrypoints through the side-aware accessor")
        void shouldResolveProviderEntrypointByEnvironment() {
            var provider = new TestGameProvider(
                    "project-zomboid",
                    "Project Zomboid",
                    "42.20.2",
                    Environment.CLIENT,
                    "zombie.gameStates.MainScreenState",
                    List.of("The Indie Stone"),
                    "PROPRIETARY",
                    List.of("https://projectzomboid.com")
            );

            var meta = provider.getMetadata();

            assertThat(meta.mainEntrypoints()).containsExactly("zombie.gameStates.MainScreenState");
            assertThat(meta.entrypointsFor(Environment.CLIENT))
                    .containsExactly("zombie.gameStates.MainScreenState");
            assertThat(meta.entrypointsFor(Environment.SERVER))
                    .containsExactly("zombie.gameStates.MainScreenState");
            assertThat(meta.mixinsFor(Environment.CLIENT)).isEmpty();
        }
    }

    @Nested
    @DisplayName("File & JAR Loading Tests")
    class FileLoadingTests {

        @TempDir
        private Path tempDir;

        @Test
        @DisplayName("Should load metadata descriptor directly from YAML file on disk")
        void shouldLoadFromYamlFile() throws IOException {
            var yamlPath = tempDir.resolve("plugin.yml");
            var content = """
                    schema: %d
                    id: file-plugin
                    name: File Plugin
                    version: 4.0.0
                    entrypoint: com.file.Main
                    authors: [FileAuthor]
                    loadBefore: [dependent-a]
                    loadAfter: [dependency-b]
                    """.formatted(SCHEMA);

            Files.writeString(yamlPath, content, StandardCharsets.UTF_8);

            var meta = manifestParser.fromYaml(yamlPath);

            assertThat(meta.id()).isEqualTo("file-plugin");
            assertThat(meta.version()).isEqualTo("4.0.0");
            assertThat(meta.authors()).containsExactly("FileAuthor");
            assertThat(meta.entrypoint()).isEqualTo("com.file.Main");
            assertThat(meta.loadBefore()).containsExactly("dependent-a");
            assertThat(meta.loadAfter()).containsExactly("dependency-b");
        }

        @Test
        @DisplayName("Should load metadata manifest from inside a physical JAR archive")
        void shouldLoadFromJarEntry() throws IOException {
            var jarFile = createTempJarWithMetadata("plugin.yml");
            var meta = manifestParser.fromJarFile(jarFile, "plugin.yml");

            assertThat(meta.id()).isEqualTo("jar-plugin");
            assertThat(meta.name()).isEqualTo("JAR Plugin");
            assertThat(meta.entrypoint()).isEqualTo("com.jar.Main");
            assertThat(meta.loadBefore()).containsExactly("post-plugin");
            assertThat(meta.loadAfter()).containsExactly("pre-plugin");
        }

        @Test
        @DisplayName("Should fail with FileNotFoundException when requested manifest entry is missing in JAR")
        void shouldFailOnMissingJarEntry() throws IOException {
            var jarFile = createTempJarWithMetadata("plugin.yml");

            assertThatThrownBy(() -> manifestParser.fromJarFile(jarFile, "nonexistent.yml"))
                    .isInstanceOf(FileNotFoundException.class)
                    .hasMessageContaining("not found in JAR");
        }

        private File createTempJarWithMetadata(String entryName) throws IOException {
            var jarFile = tempDir.resolve("test-plugin.jar").toFile();
            try (var jos = new JarOutputStream(Files.newOutputStream(jarFile.toPath()))) {
                var entry = new JarEntry(entryName);
                jos.putNextEntry(entry);
                var content = """
                        schema: %d
                        id: jar-plugin
                        name: JAR Plugin
                        version: 1.0.0
                        entrypoint: com.jar.Main
                        loadBefore:
                          - post-plugin
                        loadAfter:
                          - pre-plugin
                        """.formatted(SCHEMA);
                jos.write(content.getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
            return jarFile;
        }
    }

    /**
     * Minimal stub implementation of {@link GameProvider} for unit testing purposes.
     */
    private static final class TestGameProvider implements GameProvider {
        private final String id;
        private final String name;
        private final String version;
        private final Environment env;
        private final String entrypoint;
        private final List<String> authors;
        private final String license;
        private final List<String> contacts;

        TestGameProvider(String id, String name, String version, Environment env,
                         String entrypoint, List<String> authors, String license, List<String> contacts) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.env = env;
            this.entrypoint = entrypoint;
            this.authors = authors;
            this.license = license;
            this.contacts = contacts;
        }

        /**
         * Returns the stable provider identifier configured for this test stub.
         *
         * @return provider identifier
         */
        @Override
        public String getId() {
            return id;
        }

        /**
         * Performs no initialization because this stub only exposes metadata.
         */
        @Override
        public void init() {
        }

        /**
         * Performs no launch work because this stub only exposes metadata.
         *
         * @param args command-line arguments passed to the game
         */
        @Override
        public void launch(String[] args) {
        }

        /**
         * Returns an empty launch argument array for the test stub.
         *
         * @return empty launch argument array
         */
        @Override
        public String[] getLaunchArgs() {
            return new String[0];
        }

        /**
         * Returns the display name configured for this test stub.
         *
         * @return provider display name
         */
        @Override
        public String getName() {
            return name;
        }

        /**
         * Returns the normalized game version configured for this test stub.
         *
         * @return normalized version string
         */
        @Override
        public String getNormalizedVersion() {
            return version;
        }

        /**
         * Returns the raw game version configured for this test stub.
         *
         * @return raw version string
         */
        @Override
        public String getRawVersion() {
            return version;
        }

        /**
         * Returns the resolved current working directory as the launch directory.
         *
         * @return normalized absolute launch directory
         */
        @Override
        public Path getLaunchDirectory() {
            return Paths.get(".").toAbsolutePath().normalize();
        }

        /**
         * Returns the execution environment configured for this test stub.
         *
         * @return active environment
         */
        @Override
        public Environment getEnvironment() {
            return env;
        }

        /**
         * Returns the main class entrypoint configured for this test stub.
         *
         * @return entrypoint class name
         */
        @Override
        public String getEntrypoint() {
            return entrypoint;
        }

        /**
         * Returns the author names configured for this test stub.
         *
         * @return list of author names
         */
        @Override
        public List<String> getAuthors() {
            return authors;
        }

        /**
         * Returns the license text configured for this test stub.
         *
         * @return license string
         */
        @Override
        public String getLicense() {
            return license;
        }

        /**
         * Returns the contact entries configured for this test stub.
         *
         * @return list of contact entries
         */
        @Override
        public List<String> getContacts() {
            return contacts;
        }
    }
}
