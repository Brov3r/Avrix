package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

/**
 * Plugin stub that records its shutdown callback and then fails intentionally.
 */
public class ShutdownFailingPlugin implements Plugin {

    /**
     * Records initialization of the shutdown-failure fixture.
     *
     * @param pluginData plugin context, unused by this fixture
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        PhaseTracker.record("init:shutdown-failing");
    }

    /**
     * Records shutdown before simulating a cleanup failure.
     *
     * @throws IllegalStateException always after recording shutdown
     */
    @Override
    public void onShutdown() {
        PhaseTracker.record("shutdown:shutdown-failing");
        throw new IllegalStateException("Intentional shutdown failure");
    }
}
