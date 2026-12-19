package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for reading class bytes through a lookup-bound {@link KnotClassLoader}.
 */
@DisplayName("CompositeClassProvider bytecode source lifecycle")
class CompositeClassProviderLifecycleRegressionTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should read both JAR classes before close and reject uninitiated cached classes after close")
    void shouldReadJarClassesBeforeCloseAndInvalidateAfterClose() throws Exception {
        String firstName = "closed.First";
        String secondName = "closed.Second";
        byte[] firstBytes = fixtureClass(firstName, "first");
        byte[] secondBytes = fixtureClass(secondName, "second");
        Path jar = writeJar(tempDir.resolve("lifecycle.jar"), Map.of(
                entry(firstName), firstBytes,
                entry(secondName), secondBytes));
        KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());

        try {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            assertThat(provider.getClass(firstName)).isEqualTo(firstBytes);
            assertThat(provider.getClass(secondName)).isEqualTo(secondBytes);

            long version = loader.getClasspathVersion();
            loader.close();

            assertThat(loader.getClasspathVersion()).isEqualTo(version + 1);
            assertThatThrownBy(() -> provider.getClass(firstName))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThatThrownBy(() -> provider.getClass(secondName))
                    .isInstanceOf(ClassNotFoundException.class);
        } finally {
            loader.close();
        }
    }

    @Test
    @DisplayName("Should retain initiated local class bytes after close")
    void shouldRetainInitiatedLocalClassBytesAfterClose() throws Exception {
        String name = "closed.Initiated";
        byte[] bytes = fixtureClass(name, "initiated");
        Path jar = writeJar(tempDir.resolve("initiated.jar"), Map.of(entry(name), bytes));
        KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());

        try {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            assertThat(provider.getClass(name)).isEqualTo(bytes);
            Class<?> loaded = loader.loadClass(name);
            assertThat(loaded.getClassLoader()).isSameAs(loader);

            loader.close();

            assertThat(provider.getClass(name)).isEqualTo(bytes);
        } finally {
            loader.close();
        }
    }

    @Test
    @DisplayName("Should read an unrequested parent class from an open parent JAR after close")
    void shouldReadUnrequestedParentClassAfterClose() throws Exception {
        String name = "closed.ParentBound";
        byte[] parentBytes = fixtureClass(name, "parent");
        Path parentJar = writeJar(tempDir.resolve("parent.jar"), Map.of(entry(name), parentBytes));

        try (URLClassLoader parent = new URLClassLoader(
                new URL[]{parentJar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            KnotClassLoader loader = new KnotClassLoader(new URL[0], parent);
            try {
                CompositeClassProvider provider = new CompositeClassProvider(loader);
                loader.close();

                assertThat(provider.getClass(name)).isEqualTo(parentBytes);
            } finally {
                loader.close();
            }
        }
    }

    @Test
    @DisplayName("Should read exact base multi-release bytes from a URL without the runtime fragment")
    void shouldReadBaseMultiReleaseUrlWithoutRuntimeFragment() throws Exception {
        String name = "closed.MultiReleaseBase";
        byte[] baseBytes = fixtureClass(name, "base");
        byte[] versionedBytes = fixtureClass(name, "versioned");
        String resource = entry(name);
        Path jar = writeJar(tempDir.resolve("multi-release-base.jar"), multiReleaseManifest(), Map.of(
                resource, baseBytes,
                "META-INF/versions/9/" + resource, versionedBytes));
        URL baseUrl = jarEntryUrl(jar, resource);

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            assertThat(loader.readClassBytes(baseUrl)).isEqualTo(baseBytes);
        }
    }

    @Test
    @DisplayName("Should read unshadowed multi-release entry without opening an uncached fallback stream")
    void shouldReadUnshadowedMultiReleaseEntryWithoutFallbackStream() throws Exception {
        String name = "closed.MultiReleaseUnchanged";
        String otherName = "closed.MultiReleaseOther";
        byte[] baseBytes = fixtureClass(name, "base");
        String resource = entry(name);
        String otherResource = entry(otherName);
        Path jar = writeJar(tempDir.resolve("multi-release-unchanged.jar"), multiReleaseManifest(), Map.of(
                resource, baseBytes,
                otherResource, fixtureClass(otherName, "base"),
                "META-INF/versions/9/" + otherResource, fixtureClass(otherName, "versioned")));

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            URL resourceUrl = refusingFallbackJarEntryUrl(jar, resource);

            assertThat(loader.readClassBytes(resourceUrl)).isEqualTo(baseBytes);
        }
    }

    @Test
    @DisplayName("Should read runtime and explicit versioned URLs like a standard URLClassLoader")
    void shouldReadVersionedMultiReleaseUrlsLikeStandardClassLoader() throws Exception {
        String name = "closed.MultiReleaseVersioned";
        byte[] baseBytes = fixtureClass(name, "base");
        byte[] versionedBytes = fixtureClass(name, "versioned");
        String resource = entry(name);
        String versionedResource = "META-INF/versions/9/" + resource;
        Path jar = writeJar(tempDir.resolve("multi-release-versioned.jar"), multiReleaseManifest(), Map.of(
                resource, baseBytes,
                versionedResource, versionedBytes));
        URL baseUrl = jarEntryUrl(jar, resource);
        URL runtimeUrl = URI.create(baseUrl.toExternalForm() + "#runtime").toURL();

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
                URLClassLoader standard = new URLClassLoader(
                        new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            assertThat(loader.readClassBytes(runtimeUrl)).isEqualTo(versionedBytes);
            assertThat(loader.readClassBytes(jarEntryUrl(jar, versionedResource))).isEqualTo(versionedBytes);

            URL standardResource = standard.findResource(resource);
            assertThat(standardResource).isNotNull();
            assertThat(loader.readClassBytes(standardResource)).isEqualTo(versionedBytes);
            URLConnection connection = standardResource.openConnection();
            connection.setUseCaches(false);
            try (InputStream inputStream = connection.getInputStream()) {
                assertThat(inputStream.readAllBytes()).isEqualTo(versionedBytes);
            }
        }
    }

    private static String entry(String className) {
        return className.replace('.', '/') + ".class";
    }

    private static URL jarEntryUrl(Path jar, String resource) throws Exception {
        return URI.create("jar:" + jar.toUri().toASCIIString() + "!/" + resource).toURL();
    }

    private static URL refusingFallbackJarEntryUrl(Path jar, String resource) throws Exception {
        String externalForm = jarEntryUrl(jar, resource).toExternalForm();
        URLStreamHandler handler = new URLStreamHandler() {
            /**
             * Opens a test connection that rejects archive and stream fallback reads.
             *
             * @param url JAR entry URL to connect to
             * @return connection refusing uncached stream and direct archive access
             * @throws IOException if the JAR entry URL cannot be parsed
             */
            @Override
            protected URLConnection openConnection(URL url) throws IOException {
                return new JarURLConnection(url) {
                    /**
                     * Skips eager connection setup because only URL metadata is needed.
                     */
                    @Override
                    public void connect() {
                    }

                    /**
                     * Fails if the tested path unexpectedly opens the archive directly.
                     *
                     * @return never returns
                     * @throws AssertionError always, because direct archive access is forbidden
                     */
                    @Override
                    public JarFile getJarFile() {
                        throw new AssertionError("Unexpected archived JAR open for " + resource);
                    }

                    /**
                     * Fails if the tested path unexpectedly opens an uncached fallback stream.
                     *
                     * @return never returns
                     * @throws AssertionError always, because fallback stream access is forbidden
                     */
                    @Override
                    public InputStream getInputStream() {
                        throw new AssertionError("Unexpected uncached fallback for " + resource);
                    }
                };
            }
        };
        return URL.of(URI.create(externalForm), handler);
    }

    private static Manifest multiReleaseManifest() {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(new Attributes.Name("Multi-Release"), "true");
        return manifest;
    }

    private static byte[] fixtureClass(String name, String marker) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, marker).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private Path writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        return writeJar(jar, null, entries);
    }

    private Path writeJar(Path jar, Manifest manifest, Map<String, byte[]> entries) throws IOException {
        try (JarOutputStream output = manifest == null
                ? new JarOutputStream(Files.newOutputStream(jar))
                : new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
        return jar;
    }
}
