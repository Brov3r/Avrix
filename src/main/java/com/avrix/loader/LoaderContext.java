package com.avrix.loader;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.ServiceManager;
import com.avrix.plugins.PluginManager;
import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runtime context assembled by {@link LoaderFactory}.
 * <p>
 * Exposes the loader lifecycle operations without exposing the concrete provider and plugin manager implementations
 * to the bootstrap entrypoint.
 */
public final class LoaderContext implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoaderContext.class);

    private final KnotClassLoader classLoader;
    private final GameProvider gameProvider;
    private final LoaderProvider loaderProvider;
    private final PluginManager pluginManager;
    private final Thread contextClassLoaderOwner;
    private final ClassLoader previousContextClassLoader;
    private final AtomicBoolean closed = new AtomicBoolean();
    private boolean pluginsStopped;

    /**
     * Constructs a new loader context.
     *
     * @param classLoader    flat classloader hosting the runtime
     * @param gameProvider   active game provider
     * @param loaderProvider active loader metadata provider, may be {@code null}
     * @param pluginManager  active plugin manager
     * @throws NullPointerException if {@code classLoader}, {@code gameProvider}, or {@code pluginManager} is null
     */
    public LoaderContext(
            KnotClassLoader classLoader,
            GameProvider gameProvider,
            LoaderProvider loaderProvider,
            PluginManager pluginManager
    ) {
        this(classLoader, gameProvider, loaderProvider, pluginManager, null, null);
    }

    LoaderContext(
            KnotClassLoader classLoader,
            GameProvider gameProvider,
            LoaderProvider loaderProvider,
            PluginManager pluginManager,
            Thread contextClassLoaderOwner,
            ClassLoader previousContextClassLoader
    ) {
        this.classLoader = Objects.requireNonNull(classLoader, "KnotClassLoader cannot be null");
        this.gameProvider = Objects.requireNonNull(gameProvider, "GameProvider cannot be null");
        this.loaderProvider = loaderProvider;
        this.pluginManager = Objects.requireNonNull(pluginManager, "PluginManager cannot be null");
        this.contextClassLoaderOwner = contextClassLoaderOwner;
        this.previousContextClassLoader = previousContextClassLoader;
    }

    /**
     * Validates game launch prerequisites, initializes the plugin manager, and loads all discovered plugins.
     *
     * @throws IllegalStateException if launch prerequisites are not satisfied
     */
    public void initialize() {
        gameProvider.validateLaunch();
        pluginManager.init();
        pluginManager.loadPlugins();
    }

    /**
     * Redirects the game output streams to the loader logging subsystem.
     */
    public void redirectSystemStreams() {
        gameProvider.redirectSystemStreamsToLogger();
    }

    /**
     * Launches the game with the provided arguments.
     * <p>
     * The post-launch hook runs even when the launch fails. If both the launch sequence and the hook fail, the
     * original launch failure is rethrown and the hook failure is attached as suppressed. Fatal hook failures are
     * rethrown unchanged, and a failure is never attached to itself.
     *
     * @param args command-line arguments passed to the game
     */
    public void launch(String[] args) {
        Throwable launchFailure = null;
        try {
            long beforeLaunchStartNanos = System.nanoTime();
            gameProvider.beforeLaunch();
            long beforeLaunchDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeLaunchStartNanos);
            LOGGER.debug("Game provider beforeLaunch took {} ms", beforeLaunchDurationMillis);
            gameProvider.launch(args);
        } catch (Throwable throwable) {
            launchFailure = throwable;
            throw throwable;
        } finally {
            if (launchFailure == null) {
                gameProvider.afterLaunch();
            } else {
                runAfterLaunchSuppressingFailure(launchFailure);
            }
        }
    }

    /**
     * Invokes the post-launch hook without replacing the original launch failure.
     *
     * @param launchFailure failure raised by the launch sequence
     */
    private void runAfterLaunchSuppressingFailure(Throwable launchFailure) {
        try {
            gameProvider.afterLaunch();
        } catch (Throwable afterLaunchFailure) {
            FatalErrors.rethrowIfFatal(afterLaunchFailure);
            if (afterLaunchFailure != launchFailure) {
                launchFailure.addSuppressed(afterLaunchFailure);
            }
        }
    }

    /**
     * Returns the display name of the active game.
     *
     * @return game display name
     */
    public String getGameName() {
        return gameProvider.getName();
    }

    /**
     * Stops plugins once without releasing the game provider, output streams or classloader.
     * Other JVM shutdown hooks can still resolve game classes and write their final diagnostics.
     */
    public synchronized void stopPlugins() {
        if (pluginsStopped) {
            return;
        }
        pluginsStopped = true;
        try {
            pluginManager.close();
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.error("Failed to close plugin manager", throwable);
        }
    }

    /**
     * Stops plugins and releases the game runtime after the launch has ended.
     * Resources are released at most once. Non-fatal cleanup failures are logged.
     * A factory-installed context classloader is restored only when the creating thread calls this method
     * and still uses this runtime's classloader. Closing from another thread never changes its owner's TCCL;
     * the owner may call this method again to restore its own TCCL after resources have already been closed.
     * The first fatal failure is propagated after the remaining cleanup steps have been attempted.
     *
     * @throws VirtualMachineError if shutdown encounters a fatal JVM failure
     * @throws ThreadDeath if shutdown encounters thread termination
     */
    @Override
    public void close() {
        try {
            closeRuntime();
        } finally {
            if (Thread.currentThread() == contextClassLoaderOwner
                    && contextClassLoaderOwner.getContextClassLoader() == classLoader) {
                contextClassLoaderOwner.setContextClassLoader(previousContextClassLoader);
            }
        }
    }

    private void closeRuntime() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Error fatal = null;
        try {
            stopPlugins();
        } catch (Error failure) {
            fatal = failure;
        }

        try {
            gameProvider.close();
        } catch (Throwable throwable) {
            fatal = closeFailure(fatal, throwable, "Failed to close game provider");
        }

        try {
            classLoader.close();
        } catch (Throwable throwable) {
            fatal = closeFailure(fatal, throwable, "Failed to close KnotClassLoader");
        }

        unregisterIfSame(PluginManager.class, pluginManager);
        unregisterIfSame(GameProvider.class, gameProvider);
        unregisterIfSame(LoaderProvider.class, loaderProvider);
        unregisterIfSame(KnotClassLoader.class, classLoader);
        if (fatal != null) {
            throw fatal;
        }
    }

    private static Error closeFailure(Error first, Throwable failure, String message) {
        Error fatal = LoaderFactory.fatalError(failure);
        if (fatal == null) {
            if (failure instanceof IOException) {
                LOGGER.warn(message, failure);
            } else {
                LOGGER.error(message, failure);
            }
        } else if (first == null) {
            return fatal;
        } else if (first != fatal) {
            first.addSuppressed(fatal);
        }
        return first;
    }

    /**
     * Removes a loader-owned service registration only when it still points to the provided instance.
     * A {@code null} instance is ignored so optional registrations such as the loader provider remain supported.
     *
     * @param serviceType service contract type
     * @param instance    instance owned by this context, may be {@code null}
     * @param <T>         service type
     */
    private static <T> void unregisterIfSame(Class<T> serviceType, T instance) {
        if (instance != null) {
            ServiceManager.unregister(serviceType, instance);
        }
    }
}
