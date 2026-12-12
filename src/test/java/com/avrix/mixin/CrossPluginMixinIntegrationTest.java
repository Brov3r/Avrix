package com.avrix.mixin;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.LoadingTestProcesses;
import com.avrix.core.Metadata;
import com.avrix.plugins.DefaultPluginManager;
import com.avrix.plugins.PluginData;
import com.avrix.plugins.PluginManifestParser;
import com.avrix.plugins.PluginScanner;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import test.mixin.plugin.BasePluginServiceMixin;
import test.plugin.BasePluginService;
import test.plugin.PluginAEntrypoint;

import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end integration test validating cross-plugin mixin transformations
 * orchestrated by {@link DefaultPluginManager} and {@link KnotClassLoader}.
 */
@DisplayName("Cross-Plugin Mixin Transformation Integration Tests")
class CrossPluginMixinIntegrationTest {

    private static final int SCHEMA = Constants.METADATA_SCHEMA;

    @TempDir(cleanup = CleanupMode.ALWAYS)
    Path tempDir;

    private KnotClassLoader knotClassLoader;
    private MixinTransformer mixinTransformer;
    private DefaultPluginManager pluginManager;
    private boolean originalJarUseCaches;
    private boolean originalFileUseCaches;

    private void setUp() {
        // Disable default URL connection caching to avoid Windows file locks on temp JARs
        originalJarUseCaches = URLConnection.getDefaultUseCaches("jar");
        originalFileUseCaches = URLConnection.getDefaultUseCaches("file");
        URLConnection.setDefaultUseCaches("jar", false);
        URLConnection.setDefaultUseCaches("file", false);

        PluginAEntrypoint.executionResult = null;

        this.knotClassLoader = new KnotClassLoader(new URL[0], getClass().getClassLoader());

        GameProvider dummyGameProvider = new DummyGameProvider(tempDir);
        LoaderProvider loaderProvider = new DefaultLoaderProvider();

        this.mixinTransformer = new MixinTransformer(knotClassLoader);
        knotClassLoader.setClassTransformer(mixinTransformer);

        LoaderConfig config = LoaderConfig.defaults().withPluginsDirectory(tempDir.resolve("plugins"));
        this.pluginManager = new DefaultPluginManager(
                config,
                knotClassLoader,
                dummyGameProvider,
                loaderProvider,
                mixinTransformer,
                new PluginScanner(config),
                new PluginManifestParser()
        );
        this.pluginManager.init();
    }

    private void tearDown() throws Exception {
        try {
            if (pluginManager != null) {
                pluginManager.close();
            }
        } finally {
            try {
                if (knotClassLoader != null) {
                    knotClassLoader.close();
                }
            } finally {
                mixinTransformer = null;
                knotClassLoader = null;
                pluginManager = null;
                PluginAEntrypoint.executionResult = null;
                URLConnection.setDefaultUseCaches("jar", originalJarUseCaches);
                URLConnection.setDefaultUseCaches("file", originalFileUseCaches);
            }
        }
    }

    @Test
    @DisplayName("Should successfully apply Mixin from Plugin B onto target class in Plugin A via load order")
    void shouldTransformPluginAUsingMixinFromPluginB() throws Throwable {
        LoadingTestProcesses.runJava(tempDir, CrossPluginProbe.class, List.of(), tempDir.toString());
    }

    private void runCrossPluginScenario() throws Throwable {
        // Build JAR for Plugin A (contains BasePluginService & PluginAEntrypoint)
        File pluginAJar = createPluginAJar();

        // Build JAR for Plugin B (contains BasePluginServiceMixin)
        File pluginBJar = createPluginBJar();

        // Define metadata with topological ordering (Plugin B must load before Plugin A)
        Metadata metaA = new Metadata.Builder()
                .schema(SCHEMA)
                .id("plugin-a")
                .name("Plugin A (Target)")
                .version("1.0.0")
                .entrypoint(PluginAEntrypoint.class.getName())
                .build();

        Metadata metaB = new Metadata.Builder()
                .schema(SCHEMA)
                .id("plugin-b")
                .name("Plugin B (Mixin Provider)")
                .version("1.0.0")
                .mixins(BasePluginServiceMixin.class.getName())
                .loadBefore("plugin-a") // Guarantees Plugin B registers its mixin BEFORE Plugin A loads classes
                .build();

        // Resolve topological execution order
        List<Metadata> loadOrder = pluginManager.resolvePluginLoadOrder(List.of(metaA, metaB));

        assertThat(loadOrder)
                .extracting(Metadata::id)
                .containsExactly("plugin-b", "plugin-a");

        // Load Plugin B first (attaches JAR to KnotClassLoader and registers MixinTransformer)
        PluginData containerB = new PluginData(pluginBJar, null, null, metaB);
        pluginManager.loadPlugin(containerB);
        assertThat(pluginManager.getPlugins()).containsKey(metaB.id());
        assertThat(knotClassLoader.findResource(BasePluginServiceMixin.class.getName().replace('.', '/') + ".class")
                .toExternalForm()).contains(pluginBJar.getName());

        // Load Plugin A second (attaches JAR, instantiates entrypoint in KnotClassLoader, applies mixin)
        PluginData containerA = new PluginData(pluginAJar, null, null, metaA);
        pluginManager.loadPlugin(containerA);
        assertThat(pluginManager.getPlugins()).containsKeys(metaA.id(), metaB.id());

        // Extract execution result from KnotClassLoader's defined PluginAEntrypoint
        Class<?> loadedEntrypointClass = knotClassLoader.loadClass(PluginAEntrypoint.class.getName());
        assertThat(loadedEntrypointClass.getClassLoader()).isSameAs(knotClassLoader);
        assertThat(loadedEntrypointClass.getProtectionDomain().getCodeSource().getLocation())
                .isEqualTo(pluginAJar.toURI().toURL());
        Field resultField = loadedEntrypointClass.getField("executionResult");
        String runtimeResult = (String) resultField.get(null);

        assertThat(runtimeResult)
                .isEqualTo("INTERCEPTED_BY_PLUGIN_B: InputData")
                .doesNotContain("ORIGINAL_A");

        // Direct reflective invocation through KnotClassLoader
        Class<?> transformedServiceClass = knotClassLoader.loadClass(BasePluginService.class.getName());
        assertThat(transformedServiceClass.getClassLoader()).isSameAs(knotClassLoader);
        Object serviceInstance = transformedServiceClass.getDeclaredConstructor().newInstance();

        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodHandle calculateHandle = lookup.findVirtual(
                transformedServiceClass,
                "calculateValue",
                MethodType.methodType(String.class, String.class)
        );

        String reflectiveResult = (String) calculateHandle.invoke(serviceInstance, "DirectCall");
        assertThat(reflectiveResult).isEqualTo("INTERCEPTED_BY_PLUGIN_B: DirectCall");
    }

    private File createPluginAJar() throws Exception {
        var jarPath = tempDir.resolve("plugin-a-1.0.0.jar");
        try (var jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            addClassEntry(jos, BasePluginService.class);
            addClassEntry(jos, PluginAEntrypoint.class);
            addManifest(jos);
        }
        return jarPath.toFile();
    }

    private File createPluginBJar() throws Exception {
        var jarPath = tempDir.resolve("plugin-b-1.0.0.jar");
        try (var jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            addClassEntry(jos, BasePluginServiceMixin.class);
            addManifest(jos);
        }
        return jarPath.toFile();
    }

    private void addClassEntry(JarOutputStream jos, Class<?> clazz) throws Exception {
        String resourcePath = clazz.getName().replace('.', '/') + ".class";
        try (InputStream is = clazz.getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                throw new IOException("Missing class fixture: " + resourcePath);
            }
            jos.putNextEntry(new JarEntry(resourcePath));
            jos.write(is.readAllBytes());
            jos.closeEntry();
        }
    }

    private void addManifest(JarOutputStream jos) throws Exception {
        jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
        jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }

    private static final class DummyGameProvider implements GameProvider {
        private final Path directory;

        private DummyGameProvider(Path directory) {
            this.directory = directory;
        }

        /**
         * Returns the fixture provider identifier.
         *
         * @return {@code dummy-game}
         */
        @Override
        public String getId() {
            return "dummy-game";
        }

        /** Accepts initialization without preparing a game runtime. */
        @Override
        public void init() {
        }

        /**
         * Accepts a launch request without starting a game.
         *
         * @param args unused game arguments
         */
        @Override
        public void launch(String[] args) {
        }

        /**
         * Returns the fixture's launch arguments.
         *
         * @return an empty argument array
         */
        @Override
        public String[] getLaunchArgs() {
            return new String[0];
        }

        /**
         * Returns the fixture display name.
         *
         * @return {@code Dummy Game}
         */
        @Override
        public String getName() {
            return "Dummy Game";
        }

        /**
         * Returns the normalized fixture version.
         *
         * @return {@code 1.0.0}
         */
        @Override
        public String getNormalizedVersion() {
            return "1.0.0";
        }

        /**
         * Returns the raw fixture version.
         *
         * @return {@code 1.0.0}
         */
        @Override
        public String getRawVersion() {
            return "1.0.0";
        }

        /**
         * Returns the test-owned launch directory.
         *
         * @return temporary fixture root
         */
        @Override
        public Path getLaunchDirectory() {
            return directory;
        }

        /**
         * Returns the fixture execution environment.
         *
         * @return {@link Environment#BOTH}
         */
        @Override
        public Environment getEnvironment() {
            return Environment.BOTH;
        }

        /**
         * Returns a synthetic game entrypoint without loading it.
         *
         * @return {@code com.dummy.Main}
         */
        @Override
        public String getEntrypoint() {
            return "com.dummy.Main";
        }

        /**
         * Returns the fixture attribution.
         *
         * @return the fixture author
         */
        @Override
        public List<String> getAuthors() {
            return List.of("Author");
        }

        /**
         * Returns the fixture license.
         *
         * @return {@code MIT}
         */
        @Override
        public String getLicense() {
            return "MIT";
        }

        /**
         * Returns fixture contact information.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }
    }

    /**
     * Runs the real Mixin scenario without retaining Mixin registrations in the test worker JVM.
     */
    public static final class CrossPluginProbe {
        private CrossPluginProbe() {
        }

        /**
         * Runs the scenario and verifies restoration of both URLConnection defaults.
         *
         * @param args temporary directory supplied by the owning JUnit test
         * @throws Throwable if setup, transformation, assertions, or cleanup fail
         */
        public static void main(String[] args) throws Throwable {
            CrossPluginMixinIntegrationTest test = new CrossPluginMixinIntegrationTest();
            test.tempDir = Path.of(args[0]);
            boolean jarDefault = URLConnection.getDefaultUseCaches("jar");
            boolean fileDefault = URLConnection.getDefaultUseCaches("file");
            try {
                test.setUp();
                test.runCrossPluginScenario();
            } finally {
                test.tearDown();
                assertThat(URLConnection.getDefaultUseCaches("jar")).isEqualTo(jarDefault);
                assertThat(URLConnection.getDefaultUseCaches("file")).isEqualTo(fileDefault);
            }
        }
    }
}
