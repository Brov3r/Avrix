package test.mixin.performance.shared;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Registers the shared mixin package without changing {@code test.game.PlainGameService}.
 */
@Mixin(targets = "test.game.PlainGameService")
public abstract class FirstReuseMixin {
}
