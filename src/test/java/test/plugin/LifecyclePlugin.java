package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

/**
 * Plugin stub recording lifecycle callbacks.
 */
public class LifecyclePlugin implements Plugin {

    /**
     * Records the lifecycle plugin's initialization callback.
     *
     * @param pluginData plugin context, unused by this fixture
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        PhaseTracker.record("init:lifecycle");
    }

    /**
     * Records the lifecycle plugin's shutdown callback.
     */
    @Override
    public void onShutdown() {
        PhaseTracker.record("shutdown:lifecycle");
    }
}
