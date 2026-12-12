package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.Config;
import test.mixin.performance.shared.FirstReuseMixin;
import test.mixin.performance.shared.SecondReuseMixin;

import java.lang.reflect.Method;
import java.net.URL;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Counts iteration for accepted configs and verifies both lookup fallbacks without replacing global Mixin state.
 */
class MixinConfigurationLookupTest {

    @Test
    void shouldUseTheMatchingTailAndKeepNonTailMissingAndOrdinarySetFallbacks() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            Set<Config> before = Set.copyOf(Mixins.getConfigs());
            transformer.addMixin(FirstReuseMixin.class.getName());
            Config first = addedConfiguration(before);
            before = Set.copyOf(Mixins.getConfigs());
            transformer.addMixin(SecondReuseMixin.class.getName());
            Config second = addedConfiguration(before);

            CountingConfigs configs = new CountingConfigs();
            configs.add(first);
            configs.add(second);
            Method lookup = MixinTransformer.class.getDeclaredMethod("findConfiguration", Set.class, String.class);
            lookup.setAccessible(true);
            assertThat(lookup.invoke(null, configs, second.getName())).isSameAs(second);
            assertThat(configs.tailReads).isEqualTo(1);
            assertThat(configs.iterations).isZero();
            assertThat(lookup.invoke(null, configs, first.getName())).isSameAs(first);
            assertThat(configs.iterations).isEqualTo(1);
            assertThat(lookup.invoke(null, configs, "missing/performance/config.json")).isNull();
            assertThat(configs.iterations).isEqualTo(2);

            Set<Config> ordinary = new AbstractSet<>() {
                /**
                 * Exposes ordinary Set iteration without SequencedSet support.
                 *
                 * @return counted iterator over accepted configurations
                 */
                @Override
                public Iterator<Config> iterator() {
                    return configs.iterator();
                }

                /**
                 * Reports the number of accepted fixture configurations.
                 *
                 * @return fixture set size
                 */
                @Override
                public int size() {
                    return configs.size();
                }
            };
            assertThat(lookup.invoke(null, ordinary, second.getName())).isSameAs(second);
            assertThat(configs.iterations).isEqualTo(3);
            assertThat(configs.tailReads).isEqualTo(3);
        }
    }

    private static Config addedConfiguration(Set<Config> before) {
        return Mixins.getConfigs().stream().filter(config -> !before.contains(config)).findFirst().orElseThrow();
    }

    private static final class CountingConfigs extends LinkedHashSet<Config> {
        private int iterations;
        private int tailReads;

        /**
         * Counts full-search iterator creation.
         *
         * @return iterator over the actual accepted configurations
         */
        @Override
        public Iterator<Config> iterator() {
            iterations++;
            return super.iterator();
        }

        /**
         * Counts constant-time tail access.
         *
         * @return last accepted configuration
         */
        @Override
        public Config getLast() {
            tailReads++;
            return super.getLast();
        }
    }
}
