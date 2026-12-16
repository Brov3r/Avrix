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
         * @param args result file path and plugins directory path
         * @throws Exception if the scenario or result serialization fails
         */
        public static void main(String[] args) throws Exception {
            Path resultFile = Path.of(args[0]);
            Path pluginsDirectory = Path.of(args[1]);
            ServiceManager.clear();
            TestGameProvider.reset();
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
            try {
                LoaderFactory.create(config);
                result.setProperty("threw", "false");
            } catch (IllegalStateException exception) {
                result.setProperty("threw", "true");
                result.setProperty("exceptionMessage", String.valueOf(exception.getMessage()));
            }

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
