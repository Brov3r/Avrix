package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

/**
 * Plugin stub that fails during entrypoint initialization.
 */
public class ErrorThrowingPlugin implements Plugin {

    /**
     * Fails initialization with an intentional assertion error.
     *
     * @param pluginData plugin context, unused by this fixture
     * @throws AssertionError always to simulate initialization failure
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        throw new AssertionError("Intentional test failure");
    }
}
