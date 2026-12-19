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
    private static String executionResult;

    /**
     * Returns the result captured by the entrypoint execution.
     *
     * @return the captured execution result, or {@code null} when the entrypoint has not run
     */
    public static String getExecutionResult() {
        return executionResult;
    }

    /**
     * Clears the captured execution result.
     */
    public static void resetExecutionResult() {
        executionResult = null;
    }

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
