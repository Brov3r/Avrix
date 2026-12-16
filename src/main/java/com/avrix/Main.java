package com.avrix;

import com.avrix.core.Environment;
import com.avrix.core.LoaderConfig;
import com.avrix.loader.LoaderContext;
import com.avrix.loader.LoaderFactory;
import com.avrix.logger.LogRetention;
import com.avrix.utils.Constants;
import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Main bootstrap entrypoint for the Avrix plugin and mixin loader.
 * <p>
 * Parses command-line arguments, builds the loader configuration, creates the runtime through {@link LoaderFactory},
 * and delegates game startup to the resulting {@link LoaderContext}.
 */
public final class Main {

    /**
     * Prevents instantiation of the static bootstrap entrypoint.
     */
    private Main() {
        throw new UnsupportedOperationException("This is an entrypoint class and cannot be instantiated.");
    }

    /**
     * Bootstrap entrypoint invoked by the JVM.
     * <p>
     * Log retention runs before the first SLF4J logger is created. The logger is intentionally local to this method:
     * loading {@link Main} by itself must not initialize Logback or touch log files.
     *
     * @param args command-line arguments passed to the JVM process
     */
    public static void main(String[] args) {
        LogRetention.cleanup();
        Logger logger = LoggerFactory.getLogger(Main.class);
        long bootstrapStartTime = System.nanoTime();

        try {
            logger.info("Starting Avrix Launcher (v{})...", Constants.LOADER_VERSION);

            String[] rawArgs = (args == null) ? new String[0] : args;
            Set<String> argumentsSet = new HashSet<>(Arrays.asList(rawArgs));
            String[] gameLaunchArgs = filterLoaderArguments(rawArgs);

            String providerId = System.getProperty(
                    Constants.GAME_PROVIDER_PROPERTY,
                    Constants.AUTO_PROVIDER_ID
            );

            LoaderConfig config = new LoaderConfig(
                    Path.of(Constants.PLUGINS_FOLDER_NAME),
                    Constants.METADATA_NAME,
                    Constants.PLUGIN_EXTENSION,
                    Constants.PLUGIN_ICON_NAME,
                    providerId,
                    Environment.AUTO,
                    !argumentsSet.contains(Constants.NO_REDIRECT_FLAG_NAME),
                    argumentsSet.contains(Constants.STRICT_FLAG_NAME)
            );

            LoaderContext context = LoaderFactory.create(config, gameLaunchArgs);
            Thread shutdownHook = new Thread(context::stopPlugins, "avrix-shutdown");

            try {
                Runtime.getRuntime().addShutdownHook(shutdownHook);

                if (!config.redirectSystemStreams()) {
                    logger.info(
                            "System log stream redirection is disabled via CLI argument: [{}]",
                            Constants.NO_REDIRECT_FLAG_NAME
                    );
                } else {
                    // Approval settings were captured in LoaderFactory; an explicitly selected console frontend
                    // keeps its prompt writer on the original stream so console approval stays visible after redirect.
                    context.redirectSystemStreams();
                }

                context.initialize();

                long bootstrapDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bootstrapStartTime);
                logger.info(
                        "Avrix loader bootstrap completed in {}ms. Delegating control to {}...",
                        bootstrapDurationMillis,
                        context.getGameName()
                );

                context.launch(gameLaunchArgs);
            } finally {
                closeAfterLaunch(context, shutdownHook);
            }

        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            logger.error("A fatal error occurred during the application launch phase!", throwable);
            System.exit(1);
        }
    }

    private static void closeAfterLaunch(LoaderContext context, Thread shutdownHook) {
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException shuttingDown) {
            // Game shutdown hooks may still need the provider, streams and classpath.
            return;
        }
        context.close();
    }

    /**
     * Filters out loader-specific command-line arguments before passing them to the game process.
     *
     * @param rawArgs original JVM command-line arguments
     * @return cleaned array containing only game-specific arguments
     */
    private static String[] filterLoaderArguments(String[] rawArgs) {
        if (rawArgs.length == 0) {
            return rawArgs;
        }

        Set<String> loaderSpecificFlags = Set.of(
                Constants.NO_REDIRECT_FLAG_NAME,
                Constants.STRICT_FLAG_NAME
        );

        List<String> gameArgs = new ArrayList<>(rawArgs.length);
        for (String arg : rawArgs) {
            if (!loaderSpecificFlags.contains(arg)) {
                gameArgs.add(arg);
            }
        }

        return gameArgs.toArray(String[]::new);
    }
}
