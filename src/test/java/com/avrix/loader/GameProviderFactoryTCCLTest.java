package com.avrix.loader;

import com.avrix.api.GameProvider;
import com.avrix.provider.zomboid.ZomboidConstants;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import test.loader.TestGameProvider;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link GameProviderFactory} class loader selection and duplicate detection.
 */
@DisplayName("GameProviderFactory ClassLoader Unit Tests")
class GameProviderFactoryTCCLTest {

    @TempDir
    private Path tempDir;

    private ClassLoader originalContextClassLoader;

    @BeforeEach
    void setUp() {
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
    }

    @AfterEach
    void tearDown() {
        Thread.currentThread().setContextClassLoader(originalContextClassLoader);
    }

    @Test
    @DisplayName("Should load the test provider through an explicit class loader")
    void shouldLoadTestProviderThroughExplicitClassLoader() {
        GameProvider provider = GameProviderFactory.load(
                TestGameProvider.ID,
                getClass().getClassLoader()
        );

        assertThat(provider).isInstanceOf(TestGameProvider.class);
        assertThat(provider.getId()).isEqualTo(TestGameProvider.ID);
    }

    @Test
    @DisplayName("Should load the provider through the current thread context class loader")
    void shouldLoadProviderThroughContextClassLoader() throws IOException {
        Path root = tempDir.resolve("context-only");
        Path services = Files.createDirectories(root.resolve("META-INF").resolve("services"));
        Files.writeString(services.resolve(GameProvider.class.getName()),
                TestGameProvider.Duplicate.class.getName() + System.lineSeparator());

        assertThat(GameProviderFactory.load(TestGameProvider.ID, GameProvider.class.getClassLoader()))
                .isExactlyInstanceOf(TestGameProvider.class);
        try (URLClassLoader contextClassLoader = serviceIsolatedClassLoader(root)) {
            Thread.currentThread().setContextClassLoader(contextClassLoader);

            GameProvider provider = GameProviderFactory.load(TestGameProvider.ID);

            assertThat(provider).isExactlyInstanceOf(TestGameProvider.Duplicate.class);
            assertThat(provider.getId()).isEqualTo(TestGameProvider.ID);
        }
    }

    @Test
    @DisplayName("Should fall back to the service class loader when the context class loader is null")
    void shouldFallBackWhenContextClassLoaderIsNull() {
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(null);

        GameProvider provider = GameProviderFactory.load(TestGameProvider.ID);

        assertThat(provider).isInstanceOf(TestGameProvider.class);
    }

    @Test
    @DisplayName("Should list both available provider IDs when the requested one is missing")
    void shouldListAvailableProviderIdsWhenMissing() {
        assertThatThrownBy(() -> GameProviderFactory.load("missing-provider", getClass().getClassLoader()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No GameProvider registered for ID [missing-provider]")
                .hasMessageContaining(TestGameProvider.ID)
                .hasMessageContaining(ZomboidConstants.PROVIDER_ID);
    }

    @Test
    @DisplayName("Should reject multiple providers registered for the same ID")
    void shouldRejectDuplicateProviderIds() throws IOException {
        Path servicesDirectory = tempDir.resolve("META-INF").resolve("services");
        Files.createDirectories(servicesDirectory);
        Files.writeString(
                servicesDirectory.resolve(GameProvider.class.getName()),
                TestGameProvider.class.getName() + System.lineSeparator()
                        + TestGameProvider.Duplicate.class.getName() + System.lineSeparator()
        );

        try (URLClassLoader classLoader = new URLClassLoader(
                new URL[]{tempDir.toUri().toURL()},
                getClass().getClassLoader()
        )) {
            assertThatThrownBy(() -> GameProviderFactory.load(TestGameProvider.ID, classLoader))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Multiple GameProvider implementations registered for ID")
                    .hasMessageContaining(TestGameProvider.ID);
        }
    }

    @Test
    @DisplayName("Should select the only provider in auto mode")
    void shouldSelectSingleProviderInAutoMode() throws IOException {
        Path root = tempDir.resolve("auto-single");
        Path servicesDirectory = root.resolve("META-INF").resolve("services");
        Files.createDirectories(servicesDirectory);
        Files.writeString(
                servicesDirectory.resolve(GameProvider.class.getName()),
                TestGameProvider.class.getName() + System.lineSeparator()
        );

        try (URLClassLoader classLoader = serviceIsolatedClassLoader(root)) {
            GameProvider provider = GameProviderFactory.load(Constants.AUTO_PROVIDER_ID, classLoader);

            assertThat(provider).isInstanceOf(TestGameProvider.class);
            assertThat(provider.getId()).isEqualTo(TestGameProvider.ID);
        }
    }

    @Test
    @DisplayName("Should reject ambiguous auto mode when several providers are registered")
    void shouldRejectAmbiguousAutoMode() throws IOException {
        Path root = tempDir.resolve("auto-multiple");
        Path servicesDirectory = root.resolve("META-INF").resolve("services");
        Files.createDirectories(servicesDirectory);
        Files.writeString(
                servicesDirectory.resolve(GameProvider.class.getName()),
                TestGameProvider.class.getName() + System.lineSeparator()
                        + TestGameProvider.Duplicate.class.getName() + System.lineSeparator()
        );

        try (URLClassLoader classLoader = serviceIsolatedClassLoader(root)) {
            assertThatThrownBy(() -> GameProviderFactory.load(Constants.AUTO_PROVIDER_ID, classLoader))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Multiple GameProvider implementations registered")
                    .hasMessageContaining(TestGameProvider.ID);
        }
    }

    private URLClassLoader serviceIsolatedClassLoader(Path root) throws IOException {
        ClassLoader parent = new ClassLoader(getClass().getClassLoader()) {
            /**
             * Hides inherited provider descriptors without hiding the shared provider API.
             *
             * @param name requested resource path
             * @return the inherited resource unless it is a provider descriptor
             */
            @Override
            public URL getResource(String name) {
                if (serviceResourceName().equals(name)) {
                    return null;
                }
                return super.getResource(name);
            }

            /**
             * Excludes inherited providers so this fixture controls the complete provider list.
             *
             * @param name requested resource path
             * @return inherited resources, or an empty descriptor enumeration
             * @throws IOException if inherited resource enumeration fails
             */
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (serviceResourceName().equals(name)) {
                    return Collections.emptyEnumeration();
                }
                return super.getResources(name);
            }
        };

        return new URLClassLoader(new URL[]{root.toUri().toURL()}, parent);
    }

    private static String serviceResourceName() {
        return "META-INF/services/" + GameProvider.class.getName();
    }
}
