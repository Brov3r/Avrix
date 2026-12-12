package test.mixin.performance.shared;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Declares an invalid target inside the already registered shared mixin package.
 */
@Mixin(targets = "test.mixin.performance.shared.FirstReuseMixin")
public abstract class InvalidReuseMixin {
}
