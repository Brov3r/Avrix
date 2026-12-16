package test.loader;

import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.ServiceManager;
import com.avrix.provider.DefaultLoaderProvider;

/**
 * Test provider that replaces loader-owned registrations with equal but distinct instances before failing.
 */
public final class RollbackGameProvider extends TestGameProvider {

    /**
     * Provider identifier used by the rollback identity regression scenario.
     */
    public static final String ID = "rollback-provider";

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
     * Replaces loader-owned registrations with distinct instances and fails initialization.
     *
     * @param classLoader flat classloader supplied by the loader factory
     * @throws IllegalStateException always to trigger factory rollback
     */
    @Override
    public void init(KnotClassLoader classLoader) {
        ServiceManager.unregister(LoaderProvider.class);
        ServiceManager.register(LoaderProvider.class, new DefaultLoaderProvider());
        ServiceManager.unregister(GameProvider.class);
        ServiceManager.register(GameProvider.class, new RollbackGameProvider());
        throw new IllegalStateException("simulated rollback failure");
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
