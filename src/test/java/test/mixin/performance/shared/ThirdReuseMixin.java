package test.mixin.performance.shared;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Exercises a reused package in a rejected batch targeting {@code test.plugin.BasePluginService}.
 */
@Mixin(targets = "test.plugin.BasePluginService")
public abstract class ThirdReuseMixin {
}
