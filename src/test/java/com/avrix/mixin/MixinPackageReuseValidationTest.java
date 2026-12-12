package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Mixins;
import test.game.PerformanceReversePackageMixin;
import test.mixin.performance.shared.FirstReuseMixin;
import test.mixin.performance.shared.InvalidReuseMixin;
import test.mixin.performance.shared.SecondReuseMixin;
import test.mixin.performance.shared.ThirdReuseMixin;

import java.net.URL;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies both package invariants when new declarations reuse an established mixin package.
 */
class MixinPackageReuseValidationTest {

    @Test
    void shouldValidateForwardConflictsAndNewReversePackagesAfterPackageReuse() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            transformer.addMixin(FirstReuseMixin.class.getName());
            transformer.validateMixins(List.of(SecondReuseMixin.class.getName()));
            transformer.addMixin(SecondReuseMixin.class.getName());
            assertThat(transformer.isMixinRegistered(FirstReuseMixin.class.getName())).isTrue();
            assertThat(transformer.isMixinRegistered(SecondReuseMixin.class.getName())).isTrue();
            assertThat(loader.isClassLoaded("test.game.PlainGameService")).isFalse();
            assertThat(loader.isClassLoaded("test.game.TargetGameService")).isFalse();
            int configurations = Mixins.getConfigs().size();

            assertThatThrownBy(() -> transformer.validateMixins(List.of(InvalidReuseMixin.class.getName())))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not share its package");
            List<String> mixedBatch = List.of(
                    ThirdReuseMixin.class.getName(), PerformanceReversePackageMixin.class.getName());
            assertThatThrownBy(() -> transformer.validateMixins(mixedBatch))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Registered target");
            assertThatThrownBy(() -> transformer.addMixins(mixedBatch))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Registered target");
            assertThat(transformer.isMixinRegistered(ThirdReuseMixin.class.getName())).isFalse();
            assertThat(transformer.isMixinRegistered(PerformanceReversePackageMixin.class.getName())).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configurations);
        }
    }
}
