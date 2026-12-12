package com.avrix.provider;

import com.avrix.api.GameProvider;
import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.Metadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the default methods declared by {@link GameProvider}.
 */
@DisplayName("GameProvider Default Methods Unit Tests")
class GameProviderDefaultsTest {

    @Test
    @DisplayName("Should synthesize metadata from provider accessors")
    void shouldSynthesizeMetadataFromAccessors() {
        DefaultsProvider provider = new DefaultsProvider();
        Metadata metadata = provider.getMetadata();

        assertThat(metadata.id()).isEqualTo("defaults-provider");
        assertThat(metadata.name()).isEqualTo("Defaults Game");
        assertThat(metadata.version()).isEqualTo("2.0.0");
        assertThat(metadata.environment()).isEqualTo(Environment.SERVER);
        assertThat(metadata.authors()).containsExactly("Author One", "Author Two");
        assertThat(metadata.license()).isEqualTo("Apache-2.0");
        assertThat(metadata.contacts()).containsExactly("https://example.test/defaults");
        assertThat(metadata.entrypoint()).isEqualTo("test.Defaults");
    }

    @Test
    @DisplayName("Should return empty library paths and provider arguments by default")
    void shouldReturnEmptyCollectionsByDefault() {
        DefaultsProvider provider = new DefaultsProvider();

        assertThat(provider.getJavaLibsPath()).isEmpty();
        assertThat(provider.getNativeLibsPath()).isEmpty();
        assertThat(provider.getProviderArgs()).isEmpty();
    }

    @Test
    @DisplayName("Should provide a no-op stream redirection by default")
    void shouldProvideNoOpStreamRedirection() {
        DefaultsProvider provider = new DefaultsProvider();

        assertThatCode(provider::redirectSystemStreamsToLogger).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should provide game-agnostic cache, plugin, and approval defaults")
    void shouldProvideGameAgnosticDefaults() {
        DefaultsProvider provider = new DefaultsProvider();

        assertThat(provider.getCacheRoot().getFileName().toString()).isEqualTo(".avrix");
        assertThat(provider.getConfigRoot().getFileName().toString()).isEqualTo(".avrix");
        assertThat(provider.getPluginSources(true)).isEmpty();

        PluginApprovalGate gate = provider.createApprovalGate(Path.of("cache"), Environment.SERVER);
        Metadata metadata = provider.getMetadata();
        PluginArchive archive = PluginArchive.trusted(new File("plugin.jar"));

        assertThat(gate.evaluate(archive, metadata)).isEqualTo(PluginApprovalGate.Status.APPROVED);
    }

    @Test
    @DisplayName("Should provide no-op launch lifecycle hooks by default")
    void shouldProvideNoOpLaunchHooks() {
        DefaultsProvider provider = new DefaultsProvider();

        assertThatCode(() -> {
            provider.configure(new String[]{"-test"});
            provider.validateLaunch();
            provider.beforeLaunch();
            provider.afterLaunch();
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should delegate init with a class loader to the no-argument init")
    void shouldDelegateClassLoaderInitToNoArgumentInit() throws IOException {
        DefaultsProvider provider = new DefaultsProvider();

        try (KnotClassLoader classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            provider.init(classLoader);
        }

        assertThat(provider.initCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("Should expose immutable default collections")
    void shouldExposeImmutableDefaultCollections() {
        DefaultsProvider provider = new DefaultsProvider();

        assertThatThrownBy(() -> provider.getJavaLibsPath().add(Path.of("library.jar")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> provider.getNativeLibsPath().add(Path.of("native.dll")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> provider.getProviderArgs().put("key", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    /**
     * Minimal provider that relies exclusively on interface default methods where possible.
     */
    private static final class DefaultsProvider implements GameProvider {
        private int initCalls;

        /**
         * Records initialization delegated by the interface's classloader overload.
         */
        @Override
        public void init() {
            initCalls++;
        }

        /**
         * Provides a no-op game entrypoint for descriptor-only checks.
         *
         * @param args unused fixture arguments
         */
        @Override
        public void launch(String[] args) {
        }

        /**
         * Returns the fixture's unused launch arguments.
         *
         * @return a fresh empty argument array
         */
        @Override
        public String[] getLaunchArgs() {
            return new String[0];
        }

        /**
         * Supplies the display name used to synthesize metadata.
         *
         * @return fixture game name
         */
        @Override
        public String getName() {
            return "Defaults Game";
        }

        /**
         * Supplies the identifier used to synthesize metadata.
         *
         * @return fixture provider ID
         */
        @Override
        public String getId() {
            return "defaults-provider";
        }

        /**
         * Supplies the ordered author list for metadata checks.
         *
         * @return two immutable fixture authors
         */
        @Override
        public List<String> getAuthors() {
            return List.of("Author One", "Author Two");
        }

        /**
         * Supplies the license used to synthesize metadata.
         *
         * @return fixture license identifier
         */
        @Override
        public String getLicense() {
            return "Apache-2.0";
        }

        /**
         * Supplies contacts used to synthesize metadata.
         *
         * @return immutable fixture contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of("https://example.test/defaults");
        }

        /**
         * Supplies the normalized version used in metadata.
         *
         * @return fixture semantic version
         */
        @Override
        public String getNormalizedVersion() {
            return "2.0.0";
        }

        /**
         * Supplies the fixture's raw version without reading game bytecode.
         *
         * @return fixture raw version
         */
        @Override
        public String getRawVersion() {
            return "2.0.0";
        }

        /**
         * Supplies a path without accessing a real game installation.
         *
         * @return current relative directory
         */
        @Override
        public Path getLaunchDirectory() {
            return Path.of(".");
        }

        /**
         * Supplies a descriptor entrypoint that is never loaded.
         *
         * @return fixture entrypoint binary name
         */
        @Override
        public String getEntrypoint() {
            return "test.Defaults";
        }

        /**
         * Selects the server environment for default metadata synthesis.
         *
         * @return server environment
         */
        @Override
        public Environment getEnvironment() {
            return Environment.SERVER;
        }
    }
}
