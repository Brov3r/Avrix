package com.avrix.loader;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.Metadata;
import com.avrix.plugins.PluginData;
import com.avrix.plugins.PluginManager;
import org.junit.jupiter.api.Test;
import test.loader.TestGameProvider;

import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies launch validation before plugin initialization.
 */
public class LaunchValidationTest {

    /**
     * Verifies that invalid launch prerequisites cannot execute plugin manager operations.
     *
     * @throws Exception if the classloader cannot be closed
     */
    @Test
    public void shouldValidateBeforeInitializingPlugins() throws Exception {
        AtomicBoolean touched = new AtomicBoolean();
        var provider = new TestGameProvider() {
            /**
             * Rejects the launch to simulate a failed launch prerequisite check.
             *
             * @throws IllegalStateException always, with an invalid working directory message
             */
            @Override
            public void validateLaunch() {
                throw new IllegalStateException("Invalid working directory");
            }
        };
        PluginManager plugins = new PluginManager() {
            /**
             * Records an unexpected plugin manager initialization attempt.
             */
            @Override
            public void init() {
                touched.set(true);
            }

            /**
             * Records an unexpected plugin loading attempt.
             */
            @Override
            public void loadPlugins() {
                touched.set(true);
            }

            /**
             * Records an unexpected direct plugin load attempt.
             *
             * @param container plugin container that must not be loaded
             */
            @Override
            public void loadPlugin(PluginData container) {
                touched.set(true);
            }

            /**
             * Returns an empty plugin map because no plugins should be loaded.
             *
             * @return an empty map of loaded plugins
             */
            @Override
            public Map<String, PluginData> getPlugins() {
                return Map.of();
            }

            /**
             * Returns the candidate list unchanged because ordering must not be reached.
             *
             * @param candidates candidate plugin metadata
             * @return the same candidate list
             */
            @Override
            public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
                return candidates;
            }
        };
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
                var context = new LoaderContext(loader, provider, null, plugins)) {
            assertThatThrownBy(context::initialize).hasMessage("Invalid working directory");
            assertThat(touched).isFalse();
        }
    }
}
