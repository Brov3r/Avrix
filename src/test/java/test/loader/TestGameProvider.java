package test.loader;

import com.avrix.core.Environment;
import com.avrix.api.GameProvider;

import java.nio.file.Path;
import java.util.List;

/**
 * Test-only game provider used to exercise ServiceLoader discovery and loader runtime wiring.
 */
public class TestGameProvider implements GameProvider {

    /**
     * Provider identifier registered in the test service descriptor.
     */
    public static final String ID = "test-provider";

    /**
     * Number of {@link #init()} invocations.
     */
    private static volatile int initCalls;

    /**
     * Number of {@link #launch(String[])} invocations.
     */
    private static volatile int launchCalls;

    /**
     * Number of {@link #redirectSystemStreamsToLogger()} invocations.
     */
    private static volatile int redirectCalls;

    /**
     * Number of {@link #close()} invocations.
     */
    private static volatile int closeCalls;

    /**
     * Whether {@link #init()} should fail with a simulated error.
     */
    private static volatile boolean failInit;

    /**
     * Environment reported by this provider.
     */
    private static volatile Environment environment = Environment.BOTH;

    /**
     * Game root used when resolving relative loader paths.
     */
    private static volatile Path launchDirectory = Path.of(".");

    /**
     * Arguments captured by the most recent {@link #launch(String[])} call.
     */
    private static volatile String[] lastLaunchArgs = new String[0];

    /**
     * Returns the recorded number of successful initialization calls.
     *
     * @return number of {@link #init()} invocations
     */
    public static int getInitCalls() {
        return initCalls;
    }

    /**
     * Returns the recorded number of launch calls.
     *
     * @return number of {@link #launch(String[])} invocations
     */
    public static int getLaunchCalls() {
        return launchCalls;
    }

    /**
     * Returns the recorded number of stream redirection calls.
     *
     * @return number of {@link #redirectSystemStreamsToLogger()} invocations
     */
    public static int getRedirectCalls() {
        return redirectCalls;
    }

    /**
     * Returns the recorded number of close calls.
     *
     * @return number of {@link #close()} invocations
     */
    public static int getCloseCalls() {
        return closeCalls;
    }

    /**
     * Returns a defensive copy of the arguments captured by the most recent launch.
     *
     * @return arguments from the most recent {@link #launch(String[])} call
     */
    public static String[] getLastLaunchArgs() {
        return lastLaunchArgs.clone();
    }

    /**
     * Configures whether the next initialization should fail with a simulated error.
     *
     * @param failInit whether {@link #init()} should throw
     */
    public static void setFailInit(boolean failInit) {
        TestGameProvider.failInit = failInit;
    }

    /**
     * Configures the execution environment reported by this provider.
     *
     * @param environment execution environment to report
     */
    public static void setEnvironment(Environment environment) {
        TestGameProvider.environment = environment;
    }

    /**
     * Configures the game root reported by this provider.
     *
     * @param launchDirectory game root used for relative path resolution
     */
    public static void setLaunchDirectory(Path launchDirectory) {
        TestGameProvider.launchDirectory = launchDirectory;
    }

    /**
     * Resets all recorded invocation state.
     */
    public static void reset() {
        initCalls = 0;
        launchCalls = 0;
        redirectCalls = 0;
        closeCalls = 0;
        failInit = false;
        environment = Environment.BOTH;
        launchDirectory = Path.of(".");
        lastLaunchArgs = new String[0];
    }

    /**
     * Records successful initialization unless failure simulation is enabled.
     *
     * @throws IllegalStateException if {@link #failInit} is enabled
     */
    @Override
    public void init() {
        if (failInit) {
            throw new IllegalStateException("simulated provider init failure");
        }
        initCalls++;
    }

    /**
     * Records a launch invocation and captures a defensive copy of its arguments.
     *
     * @param args launch arguments, or {@code null} for an empty argument list
     */
    @Override
    public void launch(String[] args) {
        launchCalls++;
        lastLaunchArgs = (args == null) ? new String[0] : args.clone();
    }

    /**
     * Returns a defensive copy of the last captured launch arguments.
     *
     * @return arguments from the most recent launch
     */
    @Override
    public String[] getLaunchArgs() {
        return getLastLaunchArgs();
    }

    /**
     * Returns the fixture game's display name.
     *
     * @return {@code Test Game}
     */
    @Override
    public String getName() {
        return "Test Game";
    }

    /**
     * Returns the identifier used for service discovery.
     *
     * @return {@link #ID}
     */
    @Override
    public String getId() {
        return ID;
    }

    /**
     * Returns the fixture game's authors.
     *
     * @return a list containing {@code Test Author}
     */
    @Override
    public List<String> getAuthors() {
        return List.of("Test Author");
    }

    /**
     * Returns the fixture game's license.
     *
     * @return {@code MIT}
     */
    @Override
    public String getLicense() {
        return "MIT";
    }

    /**
     * Returns the fixture game's contact information.
     *
     * @return a list containing the test contact URL
     */
    @Override
    public List<String> getContacts() {
        return List.of("https://example.test/avrix");
    }

    /**
     * Returns the fixture game's normalized version.
     *
     * @return {@code 1.0.0}
     */
    @Override
    public String getNormalizedVersion() {
        return "1.0.0";
    }

    /**
     * Returns the fixture game's raw version.
     *
     * @return {@code 1.0.0}
     */
    @Override
    public String getRawVersion() {
        return "1.0.0";
    }

    /**
     * Returns the configured game root for relative path resolution.
     *
     * @return the current {@link #launchDirectory}
     */
    @Override
    public Path getLaunchDirectory() {
        return launchDirectory;
    }

    /**
     * Returns the fixture game's entrypoint name without loading it.
     *
     * @return {@code test.loader.TestGame}
     */
    @Override
    public String getEntrypoint() {
        return "test.loader.TestGame";
    }

    /**
     * Returns the configured execution environment.
     *
     * @return the current {@link #environment}
     */
    @Override
    public Environment getEnvironment() {
        return environment;
    }

    /**
     * Records a redirection request without replacing system streams.
     */
    @Override
    public void redirectSystemStreamsToLogger() {
        redirectCalls++;
    }

    /**
     * Records a close request without releasing external resources.
     */
    @Override
    public void close() {
        closeCalls++;
    }

    /**
     * Secondary provider sharing {@link #ID} to exercise duplicate-ID detection.
     */
    public static final class Duplicate extends TestGameProvider {
    }
}
