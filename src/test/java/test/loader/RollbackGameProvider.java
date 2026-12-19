package test.loader;

import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.ServiceManager;
import com.avrix.provider.DefaultLoaderProvider;

/**
 * Test provider that fails initialization and can replace loader-owned registrations or fail on close.
 */
public final class RollbackGameProvider extends TestGameProvider {

    /**
     * Provider identifier used by the rollback identity regression scenario.
     */
    public static final String ID = "rollback-provider";

    /**
     * Whether initialization replaces loader-owned registrations before failing.
     */
    private static volatile boolean replaceRegistrations = true;

    /**
     * Fatal error thrown by the next close invocation, or {@code null} to close normally.
     */
    private static volatile Error closeFailure;

    /**
     * Configures the rollback scenario before the loader discovers the test provider.
     *
     * @param replace whether initialization should replace the registered services
     * @param failure error to throw on close, or {@code null} for normal shutdown
     */
    public static void configure(boolean replace, Error failure) {
        replaceRegistrations = replace;
        closeFailure = failure;
    }

    /**
     * Creates the provider for service discovery.
     */
    public RollbackGameProvider() {
    }

    /**
     * Returns the rollback scenario identifier.
     *
     * @return {@link #ID}
     */
    @Override
    public String getId() {
        return ID;
    }

    /**
     * Optionally replaces loader-owned registrations with distinct instances, then fails initialization.
     *
     * @param classLoader flat classloader supplied by the loader factory
     * @throws IllegalStateException always to trigger factory rollback
     */
    @Override
    public void init(KnotClassLoader classLoader) {
        if (replaceRegistrations) {
            ServiceManager.unregister(LoaderProvider.class);
            ServiceManager.register(LoaderProvider.class, new DefaultLoaderProvider());
            ServiceManager.unregister(GameProvider.class);
            ServiceManager.register(GameProvider.class, new RollbackGameProvider());
        }
        throw new IllegalStateException("simulated rollback failure");
    }

    /**
     * Closes the provider and throws the configured fatal close failure when present.
     */
    @Override
    public void close() {
        super.close();
        Error failure = closeFailure;
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Treats every rollback provider instance as equal to this instance.
     *
     * @param other object to compare
     * @return {@code true} when the other object is a {@link RollbackGameProvider}
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof RollbackGameProvider;
    }

    /**
     * Returns a constant hash code shared by equal fixture instances.
     *
     * @return constant hash code
     */
    @Override
    public int hashCode() {
        return ID.hashCode();
    }
}
