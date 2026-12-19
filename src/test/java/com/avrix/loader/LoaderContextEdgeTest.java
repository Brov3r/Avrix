package com.avrix.loader;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.Metadata;
import com.avrix.core.ServiceManager;
import com.avrix.plugins.PluginData;
import com.avrix.plugins.PluginManager;
import com.avrix.api.GameProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Edge-case tests for {@link LoaderContext} shutdown failure handling and idempotency.
 */
@DisplayName("LoaderContext Edge Case Tests")
class LoaderContextEdgeTest {

    @Test
    @DisplayName("Should close the classloader even when the plugin manager fails")
    void shouldCloseClassLoaderWhenPluginManagerFails() {
        RecordingPluginManager pluginManager = new RecordingPluginManager();
        pluginManager.failure = new IllegalStateException("plugin shutdown failure");
        CountingClassLoader classLoader = new CountingClassLoader();
        LoaderContext context = new LoaderContext(classLoader, new StubGameProvider(), null, pluginManager);

        assertThatCode(context::close).doesNotThrowAnyException();

        assertThat(pluginManager.closeCalls).isEqualTo(1);
        assertThat(classLoader.closeCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("Should unregister loader services when the classloader close fails with an unchecked error")
    void shouldUnregisterServicesWhenClassLoaderCloseFailsWithUncheckedError() {
        CountingClassLoader classLoader = new CountingClassLoader();
        classLoader.uncheckedFailure = new IllegalStateException("classloader unchecked shutdown failure");
        RecordingPluginManager pluginManager = new RecordingPluginManager();
        StubGameProvider gameProvider = new StubGameProvider();
        LoaderContext context = new LoaderContext(classLoader, gameProvider, null, pluginManager);
        ServiceManager.clear();
        ServiceManager.register(KnotClassLoader.class, classLoader);
        ServiceManager.register(PluginManager.class, pluginManager);
        ServiceManager.register(GameProvider.class, gameProvider);

        try {
            assertThatCode(context::close).doesNotThrowAnyException();

            assertThat(ServiceManager.contains(KnotClassLoader.class)).isFalse();
            assertThat(ServiceManager.contains(PluginManager.class)).isFalse();
            assertThat(ServiceManager.contains(GameProvider.class)).isFalse();
            assertThat(classLoader.closeCalls).isEqualTo(1);
        } finally {
            ServiceManager.clear();
        }
    }

    @Test
    void shouldReleaseServicesAndPreserveFirstFatalShutdownFailure() {
        RecordingPluginManager manager = new RecordingPluginManager();
        Error first = new InternalError("plugin close");
        manager.failure = first;
        CountingClassLoader loader = new CountingClassLoader();
        loader.uncheckedFailure = new InternalError("loader close");
        LoaderContext context = new LoaderContext(loader, new StubGameProvider(), null, manager);
        ServiceManager.register(KnotClassLoader.class, loader);
        ServiceManager.register(PluginManager.class, manager);
        try {
            assertThatThrownBy(context::close).isSameAs(first);
            assertThat(first.getSuppressed()).containsExactly(loader.uncheckedFailure);
            context.close();
            assertThat(manager.closeCalls).isOne();
            assertThat(loader.closeCalls).isOne();
            assertThat(ServiceManager.contains(KnotClassLoader.class)).isFalse();
            assertThat(ServiceManager.contains(PluginManager.class)).isFalse();
        } finally {
            ServiceManager.unregister(KnotClassLoader.class, loader);
            ServiceManager.unregister(PluginManager.class, manager);
        }
    }

    @Test
    @DisplayName("Should rethrow a fatal classloader close failure")
    void shouldRethrowFatalClassLoaderCloseFailure() {
        CountingClassLoader classLoader = new CountingClassLoader();
        SimulatedVmFailure fatal = new SimulatedVmFailure();
        classLoader.uncheckedFailure = fatal;
        LoaderContext context = new LoaderContext(classLoader, new StubGameProvider(), null,
                new RecordingPluginManager());

        assertThatThrownBy(context::close).isSameAs(fatal);
    }

    @Test
    @DisplayName("Should tolerate an IOException from the classloader close")
    void shouldTolerateClassLoaderCloseFailure() {
        CountingClassLoader classLoader = new CountingClassLoader();
        classLoader.failure = new IOException("classloader shutdown failure");
        LoaderContext context = new LoaderContext(classLoader, new StubGameProvider(), null,
                new RecordingPluginManager());

        assertThatCode(context::close).doesNotThrowAnyException();

        assertThat(classLoader.closeCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("Should close each dependency only once")
    void shouldCloseEachDependencyOnce() {
        CountingClassLoader classLoader = new CountingClassLoader();
        RecordingPluginManager pluginManager = new RecordingPluginManager();
        LoaderContext context = new LoaderContext(classLoader, new StubGameProvider(), null, pluginManager);

        context.close();
        context.close();

        assertThat(pluginManager.closeCalls).isEqualTo(1);
        assertThat(classLoader.closeCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("Should tolerate a classloader that is already closed")
    void shouldTolerateAlreadyClosedClassLoader() throws IOException {
        CountingClassLoader classLoader = new CountingClassLoader();
        classLoader.close();
        LoaderContext context = new LoaderContext(classLoader, new StubGameProvider(), null,
                new RecordingPluginManager());

        assertThatCode(context::close).doesNotThrowAnyException();

        assertThat(classLoader.closeCalls).isEqualTo(2);
    }

    /**
     * Classloader that records close invocations and can simulate a shutdown failure.
     */
    private static final class CountingClassLoader extends KnotClassLoader {

        private int closeCalls;
        private IOException failure;
        private Throwable uncheckedFailure;

        private CountingClassLoader() {
            super(new URL[0], LoaderContextEdgeTest.class.getClassLoader());
        }

        /**
         * Records each shutdown attempt and closes the loader unless a failure was configured.
         *
         * @throws IOException if requested by the test or if the underlying loader cannot close
         * @throws RuntimeException if the test configured an unchecked exception
         * @throws Error if the test configured a shutdown error
         */
        @Override
        public void close() throws IOException {
            closeCalls++;
            if (failure != null) {
                throw failure;
            }
            if (uncheckedFailure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (uncheckedFailure instanceof Error errorFailure) {
                throw errorFailure;
            }
            super.close();
        }
    }

    /**
     * Plugin manager that records close invocations and can simulate a shutdown failure.
     */
    private static final class RecordingPluginManager implements PluginManager {

        private int closeCalls;
        private Throwable failure;

        /** Accepts initialization without creating plugin resources. */
        @Override
        public void init() {
        }

        /** Skips plugin discovery for shutdown tests. */
        @Override
        public void loadPlugins() {
        }

        /**
         * Records each shutdown attempt and wraps the configured failure.
         *
         * @throws IllegalStateException if the test supplied a shutdown failure
         */
        @Override
        public void close() {
            closeCalls++;
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
        }

        /**
         * Accepts a plugin without executing its entrypoints.
         *
         * @param container plugin ignored by the fixture
         */
        @Override
        public void loadPlugin(PluginData container) {
        }

        /**
         * Reports the plugins managed by this fixture.
         *
         * @return an immutable empty registry
         */
        @Override
        public Map<String, PluginData> getPlugins() {
            return Map.of();
        }

        /**
         * Preserves the supplied order without dependency resolution.
         *
         * @param candidates descriptors in fixture order
         * @return the original candidate list
         */
        @Override
        public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
            return candidates;
        }
    }

    /**
     * Minimal game provider used to construct a {@link LoaderContext}.
     */
    private static final class StubGameProvider implements GameProvider {

        /** Accepts initialization without changing the process environment. */
        @Override
        public void init() {
        }

        /**
         * Completes the launch immediately without starting a game.
         *
         * @param args command-line arguments ignored by the fixture
         */
        @Override
        public void launch(String[] args) {
        }

        /**
         * Reports the arguments retained by the fixture.
         *
         * @return a fresh empty array
         */
        @Override
        public String[] getLaunchArgs() {
            return new String[0];
        }

        /**
         * Identifies the game in diagnostic messages.
         *
         * @return the display name of the test game
         */
        @Override
        public String getName() {
            return "Test Game";
        }

        /**
         * Identifies the provider in the loader context.
         *
         * @return the stable identifier {@code test-game}
         */
        @Override
        public String getId() {
            return "test-game";
        }

        /**
         * Reports authors for the synthetic game descriptor.
         *
         * @return an empty list because the fixture has no authors
         */
        @Override
        public List<String> getAuthors() {
            return List.of();
        }

        /**
         * Supplies the license for the synthetic game descriptor.
         *
         * @return the MIT license identifier
         */
        @Override
        public String getLicense() {
            return "MIT";
        }

        /**
         * Reports contact information for the test game.
         *
         * @return an empty list because the fixture has no contact links
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }

        /**
         * Provides a fixed semantic version for dependency checks.
         *
         * @return the test version {@code 1.0.0}
         */
        @Override
        public String getNormalizedVersion() {
            return "1.0.0";
        }

        /**
         * Reports the version before normalization.
         *
         * @return the same version as {@link #getNormalizedVersion()}
         */
        @Override
        public String getRawVersion() {
            return "1.0.0";
        }

        /**
         * Uses the current directory as the synthetic installation.
         *
         * @return a relative path to the working directory
         */
        @Override
        public Path getLaunchDirectory() {
            return Path.of(".");
        }

        /**
         * Supplies an entrypoint name without resolving a game class.
         *
         * @return the synthetic binary name {@code test.Main}
         */
        @Override
        public String getEntrypoint() {
            return "test.Main";
        }

        /**
         * Allows the fixture to represent either runtime environment.
         *
         * @return {@link Environment#BOTH} for client and server tests
         */
        @Override
        public Environment getEnvironment() {
            return Environment.BOTH;
        }
    }

    /**
     * Simulated virtual machine failure used to verify fatal error propagation.
     */
    private static final class SimulatedVmFailure extends VirtualMachineError {
        private SimulatedVmFailure() {
            super("simulated fatal classloader shutdown failure");
        }
    }
}
