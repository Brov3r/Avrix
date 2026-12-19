package test.support;

import com.avrix.api.GameProvider;
import com.avrix.api.LoaderProvider;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.plugins.DefaultPluginManager;
import com.avrix.plugins.PluginManifestParser;
import com.avrix.plugins.PluginScanner;
import com.avrix.utils.Constants;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Shared fixtures for classloader and plugin-manager verification tests.
 */
public final class AvrixTestFixtures {

    /** Metadata schema used by the shared plugin descriptors and archives. */
    public static final int SCHEMA = Constants.METADATA_SCHEMA;

    private AvrixTestFixtures() {
    }

    /**
     * Builds a minimal valid metadata descriptor.
     *
     * @param id      plugin identifier
     * @param version semantic version
     * @return metadata descriptor
     */
    public static Metadata metadata(String id, String version) {
        return new Metadata.Builder()
                .schema(SCHEMA)
                .id(id)
                .name(id)
                .version(version)
                .environment(Environment.BOTH)
                .build();
    }

    /**
     * Builds a plugin manifest for the given identifier and version.
     *
     * @param id      plugin identifier
     * @param version semantic version
     * @return YAML manifest content
     */
    public static String manifest(String id, String version) {
        return """
                schema: %d
                id: %s
                name: %s
                version: %s
                environment: both
                """.formatted(SCHEMA, id, id, version);
    }

    /**
     * Builds a loader configuration for a temporary plugins directory.
     *
     * @param pluginsDirectory directory scanned for plugin archives
     * @return loader configuration
     */
    public static LoaderConfig config(Path pluginsDirectory) {
        return new LoaderConfig(
                pluginsDirectory,
                Constants.METADATA_NAME,
                Constants.PLUGIN_EXTENSION,
                Constants.PLUGIN_ICON_NAME,
                Constants.AUTO_PROVIDER_ID,
                Environment.BOTH,
                false,
                false
        );
    }

    /**
     * Builds a plugin manager wired to stub providers and a no-op mixin registrar.
     *
     * @param pluginsDirectory directory scanned for plugin archives
     * @param classLoader      flat classloader used by the manager
     * @param gameRoot         directory reported by the stub game provider
     * @return initialized-ready plugin manager
     */
    public static DefaultPluginManager manager(Path pluginsDirectory, KnotClassLoader classLoader, Path gameRoot) {
        LoaderConfig config = config(pluginsDirectory);
        return new DefaultPluginManager(
                config,
                classLoader,
                new StubGameProvider(gameRoot),
                new StubLoaderProvider(),
                mixin -> {
                },
                new PluginScanner(config),
                new PluginManifestParser()
        );
    }

    /**
     * Reads the bytecode of a test class.
     *
     * @param type class to read
     * @return class bytes
     * @throws IOException when the class resource is unavailable
     */
    public static byte[] classBytes(Class<?> type) throws IOException {
        String resourcePath = type.getName().replace('.', '/') + ".class";
        try (InputStream input = type.getClassLoader().getResourceAsStream(resourcePath)) {
            if (input == null) {
                throw new IOException("Missing class resource: " + resourcePath);
            }
            return input.readAllBytes();
        }
    }

    /**
     * Writes a JAR containing the supplied binary entries.
     *
     * @param jar     target archive
     * @param entries entry names mapped to raw bytes
     * @throws IOException when the archive cannot be written
     */
    public static void writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
    }

    /**
     * Writes a JAR containing the supplied UTF-8 text entries.
     *
     * @param jar     target archive
     * @param entries entry names mapped to text content
     * @throws IOException when the archive cannot be written
     */
    public static void writeTextJar(Path jar, Map<String, String> entries) throws IOException {
        Map<String, byte[]> binary = new LinkedHashMap<>();
        entries.forEach((name, text) -> binary.put(name, text.getBytes(StandardCharsets.UTF_8)));
        writeJar(jar, binary);
    }

    private static final class StubGameProvider implements GameProvider {

        private final Path root;

        private StubGameProvider(Path root) {
            this.root = root;
        }

        /**
         * Accepts initialization without preparing a game runtime.
         */
        @Override
        public void init() {
        }

        /**
         * Accepts a launch request without starting a game.
         *
         * @param args launch arguments, unused by this fixture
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
         * Returns the fixture game's display name.
         *
         * @return {@code Verification Game}
         */
        @Override
        public String getName() {
            return "Verification Game";
        }

        /**
         * Returns the fixture game's identifier.
         *
         * @return {@code verify-game}
         */
        @Override
        public String getId() {
            return "verify-game";
        }

        /**
         * Returns the fixture game's authors.
         *
         * @return a list containing {@code verifier}
         */
        @Override
        public List<String> getAuthors() {
            return List.of("verifier");
        }

        /**
         * Returns the fixture game's license.
         *
         * @return {@code UNLICENSED}
         */
        @Override
        public String getLicense() {
            return "UNLICENSED";
        }

        /**
         * Returns the fixture game's contact information.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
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
         * Returns the game root supplied when this fixture was created.
         *
         * @return the configured root directory
         */
        @Override
        public Path getLaunchDirectory() {
            return root;
        }

        /**
         * Returns the fixture game's entrypoint name without loading it.
         *
         * @return {@code verify.GameMain}
         */
        @Override
        public String getEntrypoint() {
            return "verify.GameMain";
        }

        /**
         * Returns the environments supported by the fixture.
         *
         * @return {@link Environment#BOTH}
         */
        @Override
        public Environment getEnvironment() {
            return Environment.BOTH;
        }
    }

    private static final class StubLoaderProvider implements LoaderProvider {

        /**
         * Returns the loader identifier used by the runtime.
         *
         * @return {@link Constants#LOADER_ID}
         */
        @Override
        public String getId() {
            return Constants.LOADER_ID;
        }

        /**
         * Returns the fixture loader's display name.
         *
         * @return {@code Avrix Loader}
         */
        @Override
        public String getName() {
            return "Avrix Loader";
        }

        /**
         * Returns the loader version used by the runtime.
         *
         * @return {@link Constants#LOADER_VERSION}
         */
        @Override
        public String getVersion() {
            return Constants.LOADER_VERSION;
        }

        /**
         * Returns the fixture loader's authors.
         *
         * @return a list containing {@code Avrix}
         */
        @Override
        public List<String> getAuthors() {
            return List.of("Avrix");
        }

        /**
         * Returns the fixture loader's license.
         *
         * @return {@code UNLICENSED}
         */
        @Override
        public String getLicense() {
            return "UNLICENSED";
        }

        /**
         * Returns the fixture loader's contact information.
         *
         * @return an empty contact list
         */
        @Override
        public List<String> getContacts() {
            return List.of();
        }

        /**
         * Builds metadata describing the fixture loader in both environments.
         *
         * @return a descriptor using the fixture's identifier, name, and version
         */
        @Override
        public Metadata getMetadata() {
            return new Metadata.Builder()
                    .schema(SCHEMA)
                    .id(getId())
                    .name(getName())
                    .version(getVersion())
                    .environment(Environment.BOTH)
                    .build();
        }
    }
}
