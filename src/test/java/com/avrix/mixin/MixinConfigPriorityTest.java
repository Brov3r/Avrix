package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies synthetic Mixin configuration priorities grow monotonically without wrapping.
 */
class MixinConfigPriorityTest {
    private static final Pattern PRIORITY = Pattern.compile("\"priority\":(-?\\d+)");

    @Test
    void shouldGrowPriorityPastLegacyModuloBoundary() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            Method mixinConfig = mixinConfigMethod();

            assertThat(priorityOf(mixinConfig, transformer, 99_999L)).isEqualTo(100_999);
            assertThat(priorityOf(mixinConfig, transformer, 100_000L)).isEqualTo(101_000);
            assertThat(priorityOf(mixinConfig, transformer, 100_001L)).isEqualTo(101_001);
        }
    }

    @Test
    void shouldRejectPriorityOverflowWithoutWrapping() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            Method mixinConfig = mixinConfigMethod();
            long lastSupportedSequence = (long) Integer.MAX_VALUE - 1_000L;

            assertThat(priorityOf(mixinConfig, transformer, lastSupportedSequence)).isEqualTo(Integer.MAX_VALUE);
            assertThatThrownBy(() -> mixinConfig.invoke(
                    transformer, "avrixverify.priority.mixins", "OverflowMixin", lastSupportedSequence + 1))
                    .isInstanceOf(InvocationTargetException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .rootCause()
                    .hasMessageContaining("priority")
                    .hasMessageContaining(String.valueOf(Integer.MAX_VALUE));
        }
    }

    private static Method mixinConfigMethod() throws NoSuchMethodException {
        Method method = MixinTransformer.class.getDeclaredMethod(
                "mixinConfig", String.class, String.class, long.class);
        method.setAccessible(true);
        return method;
    }

    private static int priorityOf(Method mixinConfig, MixinTransformer transformer, long sequence)
            throws Exception {
        String config = (String) mixinConfig.invoke(
                transformer, "avrixverify.priority.mixins", "PriorityMixin", sequence);
        Matcher matcher = PRIORITY.matcher(config);
        assertThat(matcher.find()).isTrue();
        return Integer.parseInt(matcher.group(1));
    }
}
