package com.avrix.loader;

import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.ServiceManager;
import com.avrix.plugins.PluginManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URL;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression tests for identity-based service teardown in {@link LoaderContext}.
 */
@DisplayName("LoaderContext Teardown Identity Tests")
class LoaderContextTeardownIdentityTest {

    @Test
    @DisplayName("Should keep equal but distinct service replacements when the context closes")
    void shouldKeepEqualButDistinctServiceReplacementsOnClose() throws Exception {
        ServiceManager.clear();
        try (KnotClassLoader classLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
                KnotClassLoader knotReplacement = equalKnotClassLoader()) {
            GameProvider gameProvider = equalDistinct(GameProvider.class);
            LoaderProvider loaderProvider = equalDistinct(LoaderProvider.class);
            PluginManager pluginManager = equalDistinct(PluginManager.class);

            GameProvider gameReplacement = equalDistinct(GameProvider.class);
            LoaderProvider loaderReplacement = equalDistinct(LoaderProvider.class);
            PluginManager pluginReplacement = equalDistinct(PluginManager.class);

            ServiceManager.register(GameProvider.class, gameReplacement);
            ServiceManager.register(LoaderProvider.class, loaderReplacement);
            ServiceManager.register(PluginManager.class, pluginReplacement);
            ServiceManager.register(KnotClassLoader.class, knotReplacement);

            new LoaderContext(classLoader, gameProvider, loaderProvider, pluginManager).close();

            assertThat(ServiceManager.get(GameProvider.class)).isSameAs(gameReplacement);
            assertThat(ServiceManager.get(LoaderProvider.class)).isSameAs(loaderReplacement);
            assertThat(ServiceManager.get(PluginManager.class)).isSameAs(pluginReplacement);
            assertThat(ServiceManager.get(KnotClassLoader.class)).isSameAs(knotReplacement);
        } finally {
            ServiceManager.clear();
        }
    }

    private static KnotClassLoader equalKnotClassLoader() {
        return new KnotClassLoader(new URL[0], LoaderContextTeardownIdentityTest.class.getClassLoader()) {
            /**
             * Treats every loader instance as equal to this replacement.
             *
             * @param other object to compare
             * @return {@code true} when the other object is a {@link KnotClassLoader}
             */
            @Override
            public boolean equals(Object other) {
                return other instanceof KnotClassLoader;
            }

            /**
             * Returns a constant hash code shared by equal fixture instances.
             *
             * @return constant hash code
             */
            @Override
            public int hashCode() {
                return 1;
            }
        };
    }

    private static <T> T equalDistinct(Class<T> type) {
        Object proxy = Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (self, method, args) -> switch (method.getName()) {
                    case "equals" -> self == args[0] || (args[0] != null && type.isInstance(args[0]));
                    case "hashCode" -> 1;
                    case "toString" -> "equal-distinct " + type.getSimpleName();
                    default -> null;
                }
        );
        return type.cast(proxy);
    }
}
