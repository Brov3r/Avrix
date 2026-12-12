package test.game;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Declares a package containing registered game targets while targeting {@code test.plugin.BasePluginService}.
 */
@Mixin(targets = "test.plugin.BasePluginService")
public abstract class PerformanceReversePackageMixin {
}
