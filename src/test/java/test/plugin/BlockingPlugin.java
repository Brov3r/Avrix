package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

import java.util.concurrent.TimeUnit;

/**
 * Plugin entrypoint that blocks inside {@link #onInitialize(PluginData)} until released.
 */
public final class BlockingPlugin implements Plugin {

    /**
     * Signals entry and waits for release for up to ten seconds, preserving interruption.
     *
     * @param pluginData plugin context, unused by this fixture
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        BlockingPluginState.ENTERED.countDown();
        try {
            BlockingPluginState.RELEASE.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
