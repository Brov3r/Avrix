package test.plugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;

/**
 * Isolated entrypoint for Plugin A residing outside of com.avrix.* packages.
 */
public class PluginAEntrypoint implements Plugin {

    /**
     * Captures the result of the entrypoint execution for assertions.
     */
    public static String executionResult;

    /**
     * Captures the service result to verify cross-plugin mixin interception.
     *
     * @param pluginData plugin context, unused by this fixture
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        BasePluginService service = new BasePluginService();
        executionResult = service.calculateValue("InputData");
    }
}
