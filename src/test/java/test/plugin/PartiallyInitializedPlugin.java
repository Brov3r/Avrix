package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

/**
 * Records cleanup after an initialization failure.
 */
public class PartiallyInitializedPlugin implements Plugin {

    /** Creates a partially initialized plugin fixture. */
    public PartiallyInitializedPlugin() {
    }

    /**
     * Records initialization before simulating a partial initialization failure.
     *
     * @param data plugin context, unused by this fixture
     * @throws IllegalStateException always after recording initialization
     */
    @Override
    public void onInitialize(PluginData data) {
        PhaseTracker.record("init:partial");
        throw new IllegalStateException("Partial initialization");
    }

    /**
     * Records cleanup of the partially initialized plugin.
     */
    @Override
    public void onShutdown() {
        PhaseTracker.record("shutdown:partial");
    }
}
