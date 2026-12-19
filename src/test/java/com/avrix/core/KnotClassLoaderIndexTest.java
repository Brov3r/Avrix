package com.avrix.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import test.game.TargetGameService;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression tests for the optional class resource index in {@link KnotClassLoader}.
 */
@DisplayName("KnotClassLoader class resource index")
class KnotClassLoaderIndexTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should return an indexed class resource")
    void shouldReturnIndexedClassResource() throws Exception {
        Path jar = createJar("indexed.jar", "indexed/Only.class", "indexed");

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            loader.addURL(jar.toUri().toURL(), true);

            URL resource = loader.findResource("indexed/Only.class");

            assertThat(resource).isNotNull();
            assertThat(resource.toExternalForm()).contains("indexed.jar");
        }
    }

    @Test
    @DisplayName("Should prefer an earlier non-indexed URL over a later indexed duplicate")
    void shouldPreferEarlierNonIndexedResource() throws Exception {
        Path first = createJar("first.jar", "shared/Duplicate.class", "first");
        Path second = createJar("second.jar", "shared/Duplicate.class", "second");

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            loader.addURL(first.toUri().toURL(), false);
            loader.addURL(second.toUri().toURL(), true);

            URL resource = loader.findResource("shared/Duplicate.class");

            assertThat(resource).isNotNull();
            assertThat(resource.toExternalForm()).contains("first.jar");
        }
    }

    @Test
    @DisplayName("Should prefer an earlier indexed URL over a later non-indexed duplicate")
    void shouldPreferEarlierIndexedResource() throws Exception {
        Path first = createJar("first.jar", "shared/Duplicate.class", "first");
        Path second = createJar("second.jar", "shared/Duplicate.class", "second");

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            loader.addURL(first.toUri().toURL(), true);
            loader.addURL(second.toUri().toURL(), false);

            URL resource = loader.findResource("shared/Duplicate.class");

            assertThat(resource).isNotNull();
            assertThat(resource.toExternalForm()).contains("first.jar");
        }
    }

    @Test
    @DisplayName("Should index initial classpath URLs provided to the constructor")
    void shouldIndexInitialClasspathUrls() throws Exception {
        Path jar = createJar("initial.jar", "initial/Only.class", "content");

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()},
                getClass().getClassLoader()
        )) {
            assertThat(loader.findIndexedResource("initial/Only.class")).isNotNull();
        }
    }

    @Test
    @DisplayName("Should increment the classpath version only when a new URL is registered")
    void shouldTrackClasspathVersion() throws Exception {
        Path jar = createJar("versioned.jar", "versioned/Only.class", "content");

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            long initialVersion = loader.getClasspathVersion();
            loader.addURL(jar.toUri().toURL());
            long afterFirstAdd = loader.getClasspathVersion();
            loader.addURL(jar.toUri().toURL());

            assertThat(afterFirstAdd).isEqualTo(initialVersion + 1);
            assertThat(loader.getClasspathVersion()).isEqualTo(afterFirstAdd);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false"})
    @DisplayName("Should define the runtime MR class or base fallback just like URLClassLoader")
    void shouldResolveVersionedEntriesInMultiReleaseJar(String multiRelease) throws Exception {
        Path jar = tempDir.resolve("multi-release.jar");
        String name = "loading.multirelease.Probe";
        String classPath = name.replace('.', '/') + ".class";
        String versionedPath = "META-INF/versions/" + Runtime.version().feature() + "/" + classPath;
        String futurePath = "META-INF/versions/" + (Runtime.version().feature() + 1) + "/" + classPath;

        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (multiRelease != null) {
            manifest.getMainAttributes().putValue("Multi-Release", multiRelease);
        }

        try (JarOutputStream stream = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            stream.putNextEntry(new JarEntry(classPath));
            stream.write(markerClass(name, "base"));
            stream.closeEntry();

            stream.putNextEntry(new JarEntry(versionedPath));
            stream.write(markerClass(name, "runtime"));
            stream.closeEntry();
            stream.putNextEntry(new JarEntry(futurePath));
            stream.write(markerClass(name, "future"));
            stream.closeEntry();
        }

        URL jarUrl = jar.toUri().toURL();
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader());
                URLClassLoader standard = new URLClassLoader(new URL[]{jarUrl}, ClassLoader.getPlatformClassLoader())) {
            loader.addURL(jarUrl, true);

            URL resource = loader.findResource(classPath);

            assertThat(resource).isNotNull();
            assertThat(resource).isEqualTo(standard.findResource(classPath));
            boolean enabled = "true".equals(multiRelease);
            if (enabled) {
                assertThat(resource.toExternalForm()).contains(versionedPath);
                assertThat(loader.findIndexedResource(classPath)).isNull();
            } else {
                assertThat(resource.toExternalForm()).doesNotContain("META-INF/versions/");
            }
            Class<?> actual = loader.loadClass(name);
            Class<?> expected = standard.loadClass(name);
            assertThat(actual.getClassLoader()).isSameAs(loader);
            assertThat(actual.getField("ORIGIN").get(null)).isEqualTo(enabled ? "runtime" : "base")
                    .isEqualTo(expected.getField("ORIGIN").get(null));
            assertThat(actual.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(jarUrl);
            assertThat(loader.loadClass(name)).isSameAs(actual);
        }
    }

    @Test
    @DisplayName("Should load a real class from an indexed JAR")
    void shouldLoadClassFromIndexedJar() throws Exception {
        Path jar = tempDir.resolve("classes.jar");
        try (JarOutputStream jarStream = new JarOutputStream(Files.newOutputStream(jar))) {
            addClassEntry(jarStream, TargetGameService.class);
        }

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            loader.addURL(jar.toUri().toURL(), true);

            Class<?> loaded = loader.loadClass(TargetGameService.class.getName());

            assertThat(loaded.getClassLoader()).isSameAs(loader);
            assertThat(loaded.getDeclaredConstructor().newInstance()).isNotNull();
        }
    }

    private static byte[] markerClass(String name, String origin) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V9, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, origin).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private Path createJar(String name, String entryName, String content) throws IOException {
        Path jar = tempDir.resolve(name);
        try (JarOutputStream stream = new JarOutputStream(Files.newOutputStream(jar))) {
            stream.putNextEntry(new JarEntry(entryName));
            stream.write(content.getBytes(StandardCharsets.UTF_8));
            stream.closeEntry();
        }
        return jar;
    }

    private void addClassEntry(JarOutputStream jar, Class<?> type) throws IOException {
        String path = type.getName().replace('.', '/') + ".class";
        try (InputStream stream = type.getClassLoader().getResourceAsStream(path)) {
            if (stream == null) {
                throw new IOException("Class resource not found: " + path);
            }
            jar.putNextEntry(new JarEntry(path));
            jar.write(stream.readAllBytes());
            jar.closeEntry();
        }
    }
}
