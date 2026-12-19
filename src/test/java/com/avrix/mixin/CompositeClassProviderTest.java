package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import test.game.TargetGameService;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link CompositeClassProvider}.
 */
@DisplayName("CompositeClassProvider Unit Tests")
class CompositeClassProviderTest {

    private static final ClassLoader PARENT = CompositeClassProviderTest.class.getClassLoader();

    @TempDir
    private Path tempDir;

    @Test
    void shouldUseLoaderJarCacheForBoundLocalClassOnlyWhileOpen() throws Exception {
        String name = "sample.Bound";
        byte[] bytes = fixtureClass(name);
        Path jar = tempDir.resolve("bound.jar");
        createJar(jar, Map.of("sample/Bound.class", bytes));
        AtomicInteger reads = new AtomicInteger();
        URL bound;
        var loader = new KnotClassLoader(new URL[]{jar.toUri().toURL()}, PARENT) {
            /**
             * Counts requests routed through the loader's archive cache.
             *
             * @param resource selected class resource
             * @return original class bytes
             * @throws IOException if the resource cannot be read
             */
            @Override
            public byte[] readClassBytes(URL resource) throws IOException {
                reads.incrementAndGet();
                return super.readClassBytes(resource);
            }
        };
        try (loader) {
            loader.loadClass(name);
            bound = loader.getResource("sample/Bound.class");
            assertThat(loader.ownsClassResource(name, bound)).isTrue();
            assertThat(loader.ownsClassResource(name, bound.toURI().toURL())).isFalse();
            assertThat(new CompositeClassProvider(loader).getClass("sample/Bound")).isEqualTo(bytes);
            assertThat(reads.get()).isOne();
        }
        assertThat(loader.ownsClassResource(name, bound)).isFalse();
    }

    @Test
    @DisplayName("Should reject a null KnotClassLoader")
    void shouldRejectNullClassLoader() {
        assertThatThrownBy(() -> new CompositeClassProvider((KnotClassLoader) null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("KnotClassLoader");
    }

    @Test
    @DisplayName("Should read bytecode from a KnotClassLoader URL")
    void shouldReadBytecodeThroughKnotClassLoader() throws Exception {
        byte[] expectedBytes = readClassBytes(TargetGameService.class);
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeBytes(classesDir.resolve("isolated").resolve("Fixture.class"), expectedBytes);

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);

            assertThat(provider.getClass("isolated.Fixture")).isEqualTo(expectedBytes);
        }
    }

    @Test
    @DisplayName("Should parse a class into an ASM node")
    void shouldParseClassNode() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{TargetGameService.class.getProtectionDomain().getCodeSource().getLocation()}, PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);

            ClassNode node = provider.getClassNode(TargetGameService.class.getName());

            assertThat(node.name).isEqualTo(TargetGameService.class.getName().replace('.', '/'));
            assertThat(node.methods).extracting(method -> method.name).contains("getGreeting", "executePipeline");
        }
    }

    @Test
    @DisplayName("Should forward reader flags to ClassReader.accept")
    void shouldForwardReaderFlags() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{TargetGameService.class.getProtectionDomain().getCodeSource().getLocation()}, PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);

            ClassNode node = provider.getClassNode(
                    TargetGameService.class.getName(), true, ClassReader.SKIP_CODE);

            assertThat(node.methods).extracting(method -> method.name)
                    .contains("getGreeting", "executePipeline");
            assertThat(node.methods).allSatisfy(method -> assertThat(method.instructions.size()).isZero());
        }
    }

    @Test
    @DisplayName("Should read JDK bytecode through the platform lookup")
    void shouldReadJdkBytecode() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);

            byte[] bytes = provider.getClass("java.lang.String");
            ClassNode node = provider.getClassNode("java.lang.String");

            assertThat(bytes).isNotEmpty();
            assertThat(isClassFile(bytes)).isTrue();
            assertThat(node.name).isEqualTo("java/lang/String");
        }
    }

    @Test
    @DisplayName("Should reject null and missing class names")
    void shouldRejectMissingClasses() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);

            assertThatThrownBy(() -> provider.getClass(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Class name");

            assertThatThrownBy(() -> provider.getClass("missing.absent.AbsentClass"))
                    .isInstanceOf(ClassNotFoundException.class)
                    .hasMessageContaining("Bytecode not found");

            assertThatThrownBy(() -> provider.getClassNode("missing.absent.AbsentClass"))
                    .isInstanceOf(ClassNotFoundException.class)
                    .hasMessageContaining("Bytecode not found");
        }
    }

    @Test
    @DisplayName("Should invalidate cached bytecode after a new classpath URL is registered")
    void shouldInvalidateCacheAfterUrlRegistration() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("late-classes"));
        String classPath = TargetGameService.class.getName().replace('.', '/') + ".class";
        byte[] localBytes = fixtureClass(TargetGameService.class.getName());
        writeBytes(classesDir.resolve(classPath), localBytes);

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            byte[] beforeRegistration = provider.getClass(TargetGameService.class.getName());
            assertThat(beforeRegistration).isEqualTo(readClassBytes(TargetGameService.class));

            loader.addURL(classesDir.toUri().toURL());
            byte[] afterRegistration = provider.getClass(TargetGameService.class.getName());

            assertThat(afterRegistration).isNotSameAs(beforeRegistration).isEqualTo(localBytes);
        }
    }

    @Test
    @DisplayName("Should resolve versioned classes from multi-release JARs")
    void shouldResolveMultiReleaseJarClasses() throws Exception {
        Path jarPath = tempDir.resolve("multi-release.jar");
        String classPath = TargetGameService.class.getName().replace('.', '/') + ".class";
        byte[] baseBytes = readClassBytes(TargetGameService.class);
        byte[] versionedBytes = fixtureClass(TargetGameService.class.getName(), "runtime");
        String versionedPath = "META-INF/versions/" + Runtime.version().feature() + "/" + classPath;

        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(new Attributes.Name("Multi-Release"), "true");

        try (JarOutputStream outputStream = new JarOutputStream(Files.newOutputStream(jarPath))) {
            outputStream.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            manifest.write(outputStream);
            outputStream.closeEntry();

            outputStream.putNextEntry(new JarEntry(classPath));
            outputStream.write(baseBytes);
            outputStream.closeEntry();

            outputStream.putNextEntry(new JarEntry(versionedPath));
            outputStream.write(versionedBytes);
            outputStream.closeEntry();
        }

        try (KnotClassLoader loader = new KnotClassLoader(new URL[]{jarPath.toUri().toURL()}, PARENT)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            assertThat(provider.getClass(TargetGameService.class.getName())).isEqualTo(versionedBytes);
            assertThat(provider.getClassNode(TargetGameService.class.getName()).fields)
                    .anySatisfy(field -> {
                        assertThat(field.name).isEqualTo("ORIGIN");
                        assertThat(field.value).isEqualTo("runtime");
                    });
        }
    }

    /**
     * Verifies local fallback for delegated packages whose classes are absent from the parent.
     *
     * @throws Exception if fixture creation or class loading fails
     */
    @Test
    public void shouldResolveLocalClassInParentDelegatedPackage() throws Exception {
        String name = "com.avrix.fixture.LocalOnly";
        byte[] bytes = fixtureClass(name);
        Path jar = tempDir.resolve("local.jar");
        createJar(jar, Map.of(name.replace('.', '/') + ".class", bytes));
        try (var loader = new KnotClassLoader(new URL[]{jar.toUri().toURL()}, PARENT)) {
            var provider = new CompositeClassProvider(loader);
            assertThat(loader.loadClass(name).getClassLoader()).isSameAs(loader);
            assertThat(provider.getClass(name)).isEqualTo(bytes);
        }
    }

    /**
     * Verifies that the actual parent supplies delegated bytecode ahead of colliding local classes.
     *
     * @throws Exception if fixture creation or class loading fails
     */
    @Test
    public void shouldUseActualParentBeforeLocalForDelegatedClasses() throws Exception {
        String name = "com.avrix.fixture.ParentClass";
        String resource = name.replace('.', '/') + ".class";
        byte[] parentBytes = fixtureClass(name);
        Path parentJar = tempDir.resolve("parent.jar");
        Path localJar = tempDir.resolve("collision.jar");
        createJar(parentJar, Map.of(resource, parentBytes));
        createJar(localJar, Map.of(resource, new byte[]{1, 2, 3}));

        try (var parent = new URLClassLoader(new URL[]{parentJar.toUri().toURL()}, PARENT);
                var loader = new KnotClassLoader(new URL[]{localJar.toUri().toURL()}, parent)) {
            var provider = new CompositeClassProvider(loader);
            assertThat(loader.loadClass(name).getClassLoader()).isSameAs(parent);
            assertThat(provider.getClass(name)).isEqualTo(parentBytes);
        }
    }

    /**
     * Verifies local-first resolution and actual-parent fallback for ordinary plugin packages.
     *
     * @throws Exception if fixture creation or class loading fails
     */
    @Test
    public void shouldUseLocalThenActualParentForPluginClasses() throws Exception {
        String localName = "example.fixture.Local";
        String parentName = "example.fixture.Parent";
        byte[] localBytes = fixtureClass(localName);
        byte[] parentBytes = fixtureClass(parentName);
        Path parentJar = tempDir.resolve("parent.jar");
        Path localJar = tempDir.resolve("local.jar");
        createJar(parentJar, Map.of(parentName.replace('.', '/') + ".class", parentBytes,
                localName.replace('.', '/') + ".class", new byte[]{1, 2, 3}));
        createJar(localJar, Map.of(localName.replace('.', '/') + ".class", localBytes));

        try (var parent = new URLClassLoader(new URL[]{parentJar.toUri().toURL()}, PARENT);
                var loader = new KnotClassLoader(new URL[]{localJar.toUri().toURL()}, parent)) {
            var provider = new CompositeClassProvider(loader);
            assertThat(loader.loadClass(localName).getClassLoader()).isSameAs(loader);
            assertThat(loader.loadClass(parentName).getClassLoader()).isSameAs(parent);
            assertThat(provider.getClass(localName)).isEqualTo(localBytes);
            assertThat(provider.getClass(parentName)).isEqualTo(parentBytes);
        }
    }

    /**
     * Verifies that internal and binary names resolve identically for parent-first collisions before and after
     * class initiation.
     *
     * @throws Exception if fixture creation or class loading fails
     */
    @Test
    public void shouldNormalizeInternalNamesForParentFirstCollision() throws Exception {
        String name = "com.avrix.fixture.ParentNormalized";
        String internalName = name.replace('.', '/');
        String resource = internalName + ".class";
        byte[] parentBytes = fixtureClass(name, "parent");
        byte[] localBytes = fixtureClass(name, "local");
        Path parentJar = tempDir.resolve("parent-normalized.jar");
        Path localJar = tempDir.resolve("local-normalized.jar");
        createJar(parentJar, Map.of(resource, parentBytes));
        createJar(localJar, Map.of(resource, localBytes));

        try (var parent = new URLClassLoader(new URL[]{parentJar.toUri().toURL()}, PARENT);
                var loader = new KnotClassLoader(new URL[]{localJar.toUri().toURL()}, parent)) {
            var provider = new CompositeClassProvider(loader);

            assertThat(provider.getClass(name)).isEqualTo(parentBytes);
            assertThat(provider.getClass(internalName)).isEqualTo(parentBytes);

            Class<?> loaded = Class.forName(name, false, loader);
            assertThat(loaded.getClassLoader()).isSameAs(parent);

            assertThat(provider.getClass(name)).isEqualTo(parentBytes);
            assertThat(provider.getClass(internalName)).isEqualTo(parentBytes);
        }
    }

    /**
     * Verifies that internal and binary names resolve identically for local-first plugin classes.
     *
     * @throws Exception if fixture creation or class loading fails
     */
    @Test
    public void shouldNormalizeInternalNamesForLocalFirstClasses() throws Exception {
        String name = "example.fixture.NormalizedLocal";
        String internalName = name.replace('.', '/');
        String resource = internalName + ".class";
        byte[] localBytes = fixtureClass(name, "local");
        byte[] parentBytes = fixtureClass(name, "parent");
        Path parentJar = tempDir.resolve("parent-local-first.jar");
        Path localJar = tempDir.resolve("local-first.jar");
        createJar(parentJar, Map.of(resource, parentBytes));
        createJar(localJar, Map.of(resource, localBytes));

        try (var parent = new URLClassLoader(new URL[]{parentJar.toUri().toURL()}, PARENT);
                var loader = new KnotClassLoader(new URL[]{localJar.toUri().toURL()}, parent)) {
            var provider = new CompositeClassProvider(loader);

            assertThat(provider.getClass(name)).isEqualTo(localBytes);
            assertThat(provider.getClass(internalName)).isEqualTo(localBytes);
            assertThat(Class.forName(name, false, loader).getClassLoader()).isSameAs(loader);

            assertThat(provider.getClass(name)).isEqualTo(localBytes);
            assertThat(provider.getClass(internalName)).isEqualTo(localBytes);
        }
    }

    private static byte[] fixtureClass(String name) {
        return fixtureClass(name, null);
    }

    private static byte[] fixtureClass(String name, String origin) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        if (origin != null) {
            writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    "ORIGIN", "Ljava/lang/String;", null, origin).visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] readClassBytes(Class<?> type) throws IOException {
        String resourcePath = type.getName().replace('.', '/').concat(".class");

        try (InputStream inputStream = PARENT.getResourceAsStream(resourcePath)) {
            if (inputStream == null) {
                throw new IOException("Class resource not found: " + resourcePath);
            }
            return inputStream.readAllBytes();
        }
    }

    private static void writeBytes(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        Files.write(target, bytes);
    }

    private static void createJar(Path jarPath, Map<String, byte[]> entries) throws IOException {
        try (JarOutputStream outputStream = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                outputStream.putNextEntry(new JarEntry(entry.getKey()));
                outputStream.write(entry.getValue());
                outputStream.closeEntry();
            }
        }
    }

    private static boolean isClassFile(byte[] bytes) {
        return bytes.length >= 4
                && (bytes[0] & 0xFF) == 0xCA
                && (bytes[1] & 0xFF) == 0xFE
                && (bytes[2] & 0xFF) == 0xBA
                && (bytes[3] & 0xFF) == 0xBE;
    }
}
