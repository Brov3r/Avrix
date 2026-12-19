package com.avrix.loader;

import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.LoadingTestProcesses;
import com.avrix.core.ServiceManager;
import com.avrix.provider.zomboid.ZomboidConstants;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import test.loader.RollbackGameProvider;
import test.loader.TestGameProvider;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression tests for identity-based service rollback in {@link LoaderFactory}.
 */
@DisplayName("LoaderFactory Rollback Identity Tests")
class LoaderFactoryRollbackIdentityTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Should clean up registrations and context class loader when close fails fatally during rollback")
    void shouldCleanUpWhenProviderCloseThrowsFatalErrorDuringRollback() throws Exception {
        Path resultFile = tempDir.resolve("fatal-close-result.properties");
        LoadingTestProcesses.runJava(
                tempDir,
                ChildMain.class,
                List.of("-D" + ZomboidConstants.CACHE_DIR_PROPERTY + "=" + tempDir.resolve("fatal-close-cache")),
                resultFile.toString(),
                tempDir.resolve("fatal-plugins").toString(),
                "fatal-close"
        );

        Properties result = new Properties();
        try (InputStream input = Files.newInputStream(resultFile)) {
            result.load(input);
        }

        assertThat(result.getProperty("threw")).isEqualTo("true");
        assertThat(result.getProperty("exceptionType")).isEqualTo(InternalError.class.getName());
        assertThat(result.getProperty("exceptionMessage")).contains("simulated fatal close failure");
        assertThat(result.getProperty("fatalObjectPreserved")).isEqualTo("true");
        assertThat(result.getProperty("registeredTypes")).isEmpty();
        assertThat(result.getProperty("contextClassLoaderRestored")).isEqualTo("true");
        assertThat(result.getProperty("closeCalls")).isEqualTo("1");
    }

    @Test
    @DisplayName("Should keep equal but distinct service replacements during factory rollback")
    void shouldKeepEqualButDistinctReplacementsDuringRollback() throws Exception {
        Path resultFile = tempDir.resolve("rollback-result.properties");
        LoadingTestProcesses.runJava(
                tempDir,
                ChildMain.class,
                List.of("-D" + ZomboidConstants.CACHE_DIR_PROPERTY + "=" + tempDir.resolve("child-cache")),
                resultFile.toString(),
                tempDir.resolve("plugins").toString()
        );

        Properties result = new Properties();
        try (InputStream input = Files.newInputStream(resultFile)) {
            result.load(input);
        }

        assertThat(result.getProperty("threw")).isEqualTo("true");
        assertThat(result.getProperty("exceptionMessage")).contains("simulated rollback failure");
        assertThat(result.getProperty("loaderReplacementPreserved")).isEqualTo("true");
        assertThat(result.getProperty("gameReplacementPreserved")).isEqualTo("true");
        assertThat(result.getProperty("knotUnregistered")).isEqualTo("true");
        assertThat(result.getProperty("contextClassLoaderRestored")).isEqualTo("true");
    }

    /**
     * Child JVM entry point that runs the rollback identity scenario.
     */
    public static final class ChildMain {

        private ChildMain() {
            throw new UnsupportedOperationException("Child entrypoint cannot be instantiated");
        }

        /**
         * Runs the rollback scenario and writes its result properties.
         *
         * @param args result file path, plugins directory path, and optional scenario mode
         * @throws Exception if the scenario or result serialization fails
         */
        public static void main(String[] args) throws Exception {
            Path resultFile = Path.of(args[0]);
            Path pluginsDirectory = Path.of(args[1]);
            boolean fatalClose = args.length > 2 && "fatal-close".equals(args[2]);
            ServiceManager.clear();
            TestGameProvider.reset();
            RollbackGameProvider.replaceRegistrations = !fatalClose;
            Error fatalFailure = fatalClose ? new InternalError("simulated fatal close failure") : null;
            RollbackGameProvider.closeFailure = fatalFailure;
            ClassLoader previousContextClassLoader = Thread.currentThread().getContextClassLoader();

            LoaderConfig config = new LoaderConfig(
                    pluginsDirectory,
                    Constants.METADATA_NAME,
                    Constants.PLUGIN_EXTENSION,
                    Constants.PLUGIN_ICON_NAME,
                    RollbackGameProvider.ID,
                    Environment.AUTO,
                    true,
                    false
            );

            Properties result = new Properties();
            Throwable caught = null;
            try {
                LoaderFactory.create(config);
                result.setProperty("threw", "false");
            } catch (Throwable throwable) {
                caught = throwable;
                result.setProperty("threw", "true");
                result.setProperty("exceptionType", throwable.getClass().getName());
                result.setProperty("exceptionMessage", String.valueOf(throwable.getMessage()));
            }

            result.setProperty("fatalObjectPreserved", Boolean.toString(fatalFailure != null && caught == fatalFailure));
            result.setProperty("registeredTypes", String.join(",", ServiceManager.getRegisteredTypes().stream()
                    .map(Class::getName)
                    .sorted()
                    .toList()));
            result.setProperty("closeCalls", Integer.toString(TestGameProvider.closeCalls));
            result.setProperty("loaderReplacementPreserved", Boolean.toString(
                    ServiceManager.contains(LoaderProvider.class)
            ));
            result.setProperty("gameReplacementPreserved", Boolean.toString(
                    ServiceManager.contains(GameProvider.class)
            ));
            result.setProperty("knotUnregistered", Boolean.toString(
                    !ServiceManager.contains(KnotClassLoader.class)
            ));
            result.setProperty("contextClassLoaderRestored", Boolean.toString(
                    Thread.currentThread().getContextClassLoader() == previousContextClassLoader
            ));

            try (OutputStream output = Files.newOutputStream(resultFile)) {
                result.store(output, "LoaderFactory rollback identity result");
            }
        }
    }
}
