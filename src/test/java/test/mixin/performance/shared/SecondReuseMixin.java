package test.mixin.performance.shared;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Reuses the shared mixin package without changing {@code test.game.TargetGameService}.
 */
@Mixin(targets = "test.game.TargetGameService")
public abstract class SecondReuseMixin {
}
