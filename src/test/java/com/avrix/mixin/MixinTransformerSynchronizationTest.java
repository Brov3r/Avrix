package com.avrix.mixin;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the synchronized entry points of the mixin transformer.
 */
class MixinTransformerSynchronizationTest {

    /**
     * Verifies that registration holds the instance monitor while transformation does not serialize all classes.
     *
     * @throws Exception if a method cannot be inspected
     */
    @Test
    void shouldNotSerializeTransformationButShouldSynchronizeRegistration() throws Exception {
        assertThat(isSynchronized("transform", String.class, byte[].class)).isFalse();
        assertThat(isSynchronized("addMixin", String.class)).isTrue();
        assertThat(isSynchronized("addMixin", String.class, String.class)).isTrue();
        assertThat(isSynchronized("validateMixins", Collection.class)).isTrue();
        assertThat(isSynchronized("addMixins", Collection.class)).isTrue();
    }

    private static boolean isSynchronized(String methodName, Class<?>... parameterTypes) throws Exception {
        Method method = MixinTransformer.class.getDeclaredMethod(methodName, parameterTypes);
        return Modifier.isSynchronized(method.getModifiers());
    }
}
