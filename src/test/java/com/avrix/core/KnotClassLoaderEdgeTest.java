package com.avrix.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.LoggerFactory;
import test.game.TargetGameService;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.JarURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Edge-case tests for {@link KnotClassLoader} resource, native library, class definition, and URL handling.
 */
@DisplayName("KnotClassLoader Edge Case Tests")
class KnotClassLoaderEdgeTest {

    private static final ClassLoader PARENT = KnotClassLoaderEdgeTest.class.getClassLoader();

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should ignore duplicate native path registrations")
    void shouldIgnoreDuplicateNativePathRegistrations() throws Exception {
        Path nativeDir = Files.createDirectories(tempDir.resolve("native"));
        Path library = Files.writeString(nativeDir.resolve("dupe.dll"), "stub");

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.addNativePath(nativeDir);
            loader.addNativePath(nativeDir);

            String resolved = loader.resolveLibrary("dupe");

            assertThat(resolved).isNotNull();
            assertThat(Path.of(resolved)).isEqualTo(library.toAbsolutePath().normalize());
        }
    }

    @Test
    @DisplayName("Should scan every candidate and return null when no native file matches")
    void shouldScanAllCandidatesWhenNoNativeFileMatches() throws Exception {
        Path nativeDir = Files.createDirectories(tempDir.resolve("native-empty"));
        Files.writeString(nativeDir.resolve("unrelated.txt"), "stub");

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.addNativePath(nativeDir);

            assertThat(loader.resolveLibrary("absentlib")).isNull();
        }
    }

    @Test
    @DisplayName("Should resolve a lib-prefixed macOS style native library")
    void shouldResolveLibPrefixedNativeLibrary() throws Exception {
        Path nativeDir = Files.createDirectories(tempDir.resolve("native-lib"));
        Path library = Files.writeString(nativeDir.resolve("libedge.dylib"), "stub");

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.addNativePath(nativeDir);

            String resolved = loader.resolveLibrary("edge");

            assertThat(resolved).isNotNull();
            assertThat(Path.of(resolved)).isEqualTo(library.toAbsolutePath().normalize());
        }
    }

    @Test
    @DisplayName("Should prefer the first registered native directory for duplicate library names")
    void shouldPreferFirstRegisteredNativeDirectory() throws Exception {
        Path firstDir = Files.createDirectories(tempDir.resolve("native-first"));
        Path secondDir = Files.createDirectories(tempDir.resolve("native-second"));
        Path firstLibrary = Files.writeString(firstDir.resolve("dupe.dll"), "first");
        Files.writeString(secondDir.resolve("dupe.dll"), "second");

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.addNativePath(firstDir);
            loader.addNativePath(secondDir);

            String resolved = loader.resolveLibrary("dupe");

            assertThat(resolved).isEqualTo(firstLibrary.toAbsolutePath().normalize().toString());
        }
    }

    @Test
    @DisplayName("Should prefer a higher-priority candidate name across native directories")
    void shouldPreferCandidatePriorityAcrossDirectories() throws Exception {
        Path firstDir = Files.createDirectories(tempDir.resolve("native-priority-first"));
        Path secondDir = Files.createDirectories(tempDir.resolve("native-priority-second"));
        String mappedName = System.mapLibraryName("priority");
        Files.writeString(firstDir.resolve("priority"), "lower-priority");
        Path mappedLibrary = Files.writeString(secondDir.resolve(mappedName), "higher-priority");

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.addNativePath(firstDir);
            loader.addNativePath(secondDir);

            String resolved = loader.resolveLibrary("priority");

            assertThat(resolved).isEqualTo(mappedLibrary.toAbsolutePath().normalize().toString());
        }
    }

    @Test
    @DisplayName("Should delegate native library lookup to a parent KnotClassLoader")
    void shouldDelegateNativeLookupToParentKnotClassLoader() throws Exception {
        Path nativeDir = Files.createDirectories(tempDir.resolve("native-parent"));
        Path library = Files.writeString(nativeDir.resolve(System.mapLibraryName("parentlib")), "parent");

        try (TestableKnotClassLoader parent = new TestableKnotClassLoader(new URL[0], PARENT)) {
            parent.addNativePath(nativeDir);

            try (TestableKnotClassLoader child = new TestableKnotClassLoader(new URL[0], parent)) {
                String resolved = child.resolveLibrary("parentlib");

                assertThat(resolved).isEqualTo(library.toAbsolutePath().normalize().toString());
            }
        }
    }

    @Test
    @DisplayName("Should fall back to local resolution when the parent cannot load a delegated class")
    void shouldFallBackWhenParentDelegationFails() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        ClassLoadingPolicy policy = ClassLoadingPolicy.builder()
                .delegateToParent("test.game.")
                .build();

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                new URL[]{classesDir.toUri().toURL()},
                new SelectiveParent(TargetGameService.class.getName(), PARENT),
                policy)) {
            Class<?> loaded = loader.loadClass(TargetGameService.class.getName());

            assertThat(loaded.getClassLoader()).isSameAs(loader);
        }
    }

    @Test
    @DisplayName("Should resolve a locally defined class when the resolve flag is set")
    void shouldResolveLocallyDefinedClass() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            Class<?> loaded = loader.loadResolved(TargetGameService.class.getName());

            assertThat(loaded.getClassLoader()).isSameAs(loader);
        }
    }

    @Test
    @DisplayName("Should propagate transformation failures when strict transformation is enabled")
    void shouldPropagateTransformationFailureInStrictMode() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("strict-failure-classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            loader.setClassTransformer((name, bytes) -> {
                throw new IllegalStateException("simulated mixin failure");
            });
            loader.setStrictTransformationFailures(true);

            assertThatThrownBy(() -> loader.findClassDirect(TargetGameService.class.getName()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to transform class")
                    .hasCauseInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("Should use raw bytecode when strict transformation is disabled")
    void shouldUseRawBytecodeWhenTransformationFailsLeniently() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("lenient-failure-classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            loader.setClassTransformer((name, bytes) -> {
                throw new IllegalStateException("simulated mixin failure");
            });

            Class<?> loaded = loader.findClassDirect(TargetGameService.class.getName());

            assertThat(loaded).isNotNull();
            assertThat(loaded.getDeclaredConstructor().newInstance()).isNotNull();
        }
    }

    @Test
    @DisplayName("Should wrap resource read failures in ClassNotFoundException")
    void shouldWrapResourceReadFailure() throws Exception {
        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.resourceOverride = failingReadUrl();

            assertThatThrownBy(() -> loader.findClassDirect("fake.Broken"))
                    .isInstanceOf(ClassNotFoundException.class)
                    .hasMessageContaining("Failed to read bytecode for: fake.Broken")
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    @DisplayName("Should keep the resource URL as code source when the connection cannot be reopened")
    void shouldFallBackWhenCodeSourceConnectionFails() throws Exception {
        byte[] classBytes = readClassBytes(TargetGameService.class.getName());
        URL flaky = flakyCodeSourceUrl(classBytes);

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.resourceOverride = flaky;

            Class<?> loaded = loader.findClassDirect(TargetGameService.class.getName());

            assertThat(loaded.getClassLoader()).isSameAs(loader);
            assertThat(loaded.getProtectionDomain().getCodeSource().getLocation().toExternalForm())
                    .isEqualTo(flaky.toExternalForm());
        }
    }

    @Test
    @DisplayName("Should reuse the resource connection to resolve the code source")
    void shouldReuseResourceConnectionForCodeSource() throws Exception {
        byte[] classBytes = readClassBytes(TargetGameService.class.getName());
        URL expectedJarUrl = URI.create("https://example.invalid/expected.jar").toURL();
        AtomicInteger opens = new AtomicInteger();
        URL resource = rawCharacterJarUrl(classBytes, expectedJarUrl, opens);

        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(new URL[0], PARENT)) {
            loader.resourceOverride = resource;

            Class<?> loaded = loader.findClassDirect(TargetGameService.class.getName());

            assertThat(resource.toExternalForm()).contains("[");
            assertThat(opens.get()).isEqualTo(1);
            assertThat(loaded.getProtectionDomain().getCodeSource().getLocation().toExternalForm())
                    .isEqualTo(expectedJarUrl.toExternalForm());
        }
    }

    @Test
    @DisplayName("Should fall back to the external form for resources with unparseable URIs")
    void shouldUseExternalFormForUnparseableResourceUrl() throws Exception {
        LoadingTestProcesses.runJava(tempDir, CollisionProbe.class,
                List.of("-Davrix.debug.resourceCollisions=true"), tempDir.toString(), "malformed");
    }

    @Test
    @DisplayName("Should tolerate failures while enumerating colliding resources")
    void shouldTolerateCollisionEnumerationFailure() throws Exception {
        LoadingTestProcesses.runJava(tempDir, CollisionProbe.class,
                List.of("-Davrix.debug.resourceCollisions=true"), tempDir.toString(), "failure");
    }

    @Test
    @DisplayName("Should report the first occurrence and enumerate all colliding resources")
    void shouldFindResourceAcrossCollidingEntries() throws Exception {
        Path firstDir = Files.createDirectories(tempDir.resolve("first"));
        Path secondDir = Files.createDirectories(tempDir.resolve("second"));
        Files.createDirectories(firstDir.resolve("shared"));
        Files.createDirectories(secondDir.resolve("shared"));
        Files.writeString(firstDir.resolve("shared/data.txt"), "first");
        Files.writeString(secondDir.resolve("shared/data.txt"), "second");

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{firstDir.toUri().toURL(), secondDir.toUri().toURL()}, PARENT)) {
            URL resource = loader.findResource("shared/data.txt");

            assertThat(resource).isNotNull();
            assertThat(resource.toExternalForm()).contains("first");
            assertThat(Collections.list(loader.findResources("shared/data.txt"))).hasSize(2);
            assertThat(loader.findResource("shared/data.txt")).isNotNull();
        }
    }

    @Test
    @DisplayName("Should return null for missing and empty resource names")
    void shouldReturnNullForMissingAndEmptyResources() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], PARENT)) {
            assertThat(loader.findResource("missing.txt")).isNull();
            assertThat(loader.findResource("")).isNull();
        }
    }

    @Test
    @DisplayName("Should deduplicate URLs that normalize to the same location")
    void shouldDeduplicateNormalizedUrls() throws Exception {
        Files.createDirectories(tempDir.resolve("norm"));
        String rawPath = tempDir.toUri().getRawPath();
        URL direct = URI.create("file:" + rawPath + "norm").toURL();
        URL dotted = URI.create("file:" + rawPath + "norm/../norm").toURL();

        try (KnotClassLoader loader = new KnotClassLoader(new URL[]{direct}, PARENT)) {
            loader.addURL(dotted);

            assertThat(loader.getURLs()).containsExactly(direct);
        }
    }

    @Test
    @DisplayName("Should format display names for non-file, root, and fragment URLs")
    void shouldFormatDisplayNamesForSpecialUrls() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], PARENT)) {
            loader.addURL(URI.create("http://example.com/plugin.jar").toURL());
            loader.addURL(URI.create("file:/").toURL());
            loader.addURL(URI.create("file:" + tempDir.toUri().getRawPath() + "placeholder.txt#fragment").toURL());

            assertThat(loader.getURLs()).hasSize(3);
        }
    }

    @Test
    @DisplayName("Should reuse an already defined package for additional local classes")
    void shouldReuseDefinedPackage() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        byte[] patched = replaceAscii(
                readClassBytes(TargetGameService.class.getName()),
                "TargetGameService",
                "TargetGameServicX");
        Path patchedFile = classesDir.resolve("test/game/TargetGameServicX.class");
        Files.createDirectories(patchedFile.getParent());
        Files.write(patchedFile, patched);

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            Class<?> first = loader.loadClass(TargetGameService.class.getName());
            Class<?> second = loader.loadClass("test.game.TargetGameServicX");

            assertThat(first.getPackage()).isNotNull();
            assertThat(second.getPackage()).isSameAs(first.getPackage());
            assertThat(second.getPackage().getName()).isEqualTo("test.game");
        }
    }

    @Test
    @DisplayName("Should define a real class in the unnamed package")
    void shouldLoadDefaultPackageClass() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, "PlainClass", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, "unnamed").visitEnd();
        writer.visitEnd();
        Files.write(tempDir.resolve("PlainClass.class"), writer.toByteArray());
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{tempDir.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> loaded = loader.loadClass("PlainClass");
            assertThat(loaded.getClassLoader()).isSameAs(loader);
            assertThat(loaded.getPackageName()).isEmpty();
            assertThat(loaded.getField("ORIGIN").get(null)).isEqualTo("unnamed");
        }
    }

    @Test
    @DisplayName("Should reuse the package actually defined by a competing thread")
    void shouldReuseConcurrentPackageDefinitionWinner() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        ExecutorService executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory());
        try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            loader.packageDefinitionEntered = new CountDownLatch(1);
            loader.releasePackageDefinition = new CountDownLatch(1);
            try {
                Future<Class<?>> contender = executor.submit(
                        () -> loader.findClassDirect(TargetGameService.class.getName()));
                assertThat(loader.packageDefinitionEntered.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Package> winningDefinition = executor.submit(() -> loader.defineWinningPackage("test.game"));
                Package winner = winningDefinition.get(5, TimeUnit.SECONDS);
                assertThat(loader.getDefinedPackage("test.game")).isSameAs(winner);

                loader.releasePackageDefinition.countDown();
                Class<?> loaded = contender.get(5, TimeUnit.SECONDS);
                assertThat(loader.packageDefinitionConflicts.get()).isEqualTo(1);
                assertThat(loaded.getClassLoader()).isSameAs(loader);
                assertThat(loaded.getPackage()).isSameAs(winner);
            } finally {
                loader.releasePackageDefinition.countDown();
                executor.shutdownNow();
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    @DisplayName("Should define a class from transformer-provided bytes")
    void shouldUseTransformerProvidedBytes() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        writeClassFile(classesDir, TargetGameService.class.getName());

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, PARENT)) {
            loader.setClassTransformer((className, rawBytes) ->
                    replaceAscii(rawBytes, "Hello, ", "Howdy, "));

            Class<?> loaded = loader.loadClass(TargetGameService.class.getName());
            Object instance = loaded.getDeclaredConstructor().newInstance();
            Method greeting = loaded.getMethod("getGreeting", String.class);

            assertThat(greeting.invoke(instance, "World")).isEqualTo("Howdy, World");
        }
    }

    @Test
    @DisplayName("Should use the archive URL as the code source for classes loaded from a JAR")
    void shouldUseArchiveAsCodeSource() throws Exception {
        Path jar = tempDir.resolve("classes.jar");
        try (JarOutputStream jarOutput = new JarOutputStream(Files.newOutputStream(jar))) {
            jarOutput.putNextEntry(new JarEntry("test/game/TargetGameService.class"));
            jarOutput.write(readClassBytes(TargetGameService.class.getName()));
            jarOutput.closeEntry();
        }

        boolean previousUseCaches = URLConnection.getDefaultUseCaches("jar");
        URLConnection.setDefaultUseCaches("jar", false);
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, PARENT)) {
            Class<?> loaded = loader.loadClass(TargetGameService.class.getName());
            URI location = loaded.getProtectionDomain().getCodeSource().getLocation().toURI();

            assertThat(loaded.getClassLoader()).isSameAs(loader);
            assertThat(Path.of(location)).isEqualTo(jar.toAbsolutePath().normalize());
        } finally {
            URLConnection.setDefaultUseCaches("jar", previousUseCaches);
        }
    }

    @Test
    @DisplayName("Should remain safe for resource lookups after close")
    void shouldHandleResourceLookupAfterClose() throws Exception {
        Path resourcesDir = Files.createDirectories(tempDir.resolve("resources"));
        Files.createDirectories(resourcesDir.resolve("shared"));
        Files.writeString(resourcesDir.resolve("shared/data.txt"), "data");

        KnotClassLoader loader = new KnotClassLoader(
                new URL[]{resourcesDir.toUri().toURL()}, PARENT);

        assertThat(loader.findResource("shared/data.txt")).isNotNull();

        loader.close();
        loader.close();

        assertThatCode(() -> loader.findResource("shared/data.txt"))
                .doesNotThrowAnyException();
        assertThat(loader.findResource("shared/absent.txt")).isNull();
    }

    private static void writeClassFile(Path root, String className) throws IOException {
        String resourcePath = className.replace('.', '/').concat(".class");
        Path target = root.resolve(resourcePath.replace('/', File.separatorChar));
        Files.createDirectories(target.getParent());
        Files.write(target, readClassBytes(className));
    }

    private static byte[] readClassBytes(String className) throws IOException {
        String resourcePath = className.replace('.', '/').concat(".class");
        try (InputStream inputStream = PARENT.getResourceAsStream(resourcePath)) {
            if (inputStream == null) {
                throw new IOException("Class resource not found: " + resourcePath);
            }
            return inputStream.readAllBytes();
        }
    }

    private static byte[] replaceAscii(byte[] source, String from, String to) {
        byte[] needle = from.getBytes(StandardCharsets.US_ASCII);
        byte[] replacement = to.getBytes(StandardCharsets.US_ASCII);
        if (needle.length != replacement.length) {
            throw new IllegalArgumentException("Replacement must have the same length as the pattern");
        }

        byte[] result = source.clone();
        boolean replaced = false;
        for (int index = 0; index <= result.length - needle.length; index++) {
            boolean matches = true;
            for (int offset = 0; offset < needle.length; offset++) {
                if (result[index + offset] != needle[offset]) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                System.arraycopy(replacement, 0, result, index, replacement.length);
                replaced = true;
                index += needle.length - 1;
            }
        }

        if (!replaced) {
            throw new IllegalArgumentException("Pattern not found in byte array: " + from);
        }
        return result;
    }

    private static URL failingReadUrl() throws MalformedURLException {
        URLStreamHandler handler = new URLStreamHandler() {
            /**
             * Creates a connection whose input stream always fails.
             *
             * @param url resource address for the connection
             * @return a connection that simulates a read failure
             */
            @Override
            protected URLConnection openConnection(URL url) {
                return new URLConnection(url) {
                    /**
                     * Accepts connection requests without performing I/O.
                     */
                    @Override
                    public void connect() {
                    }

                    /**
                     * Simulates failure to open the resource stream.
                     *
                     * @return no stream, because this method always throws
                     * @throws IOException always to simulate a read failure
                     */
                    @Override
                    public InputStream getInputStream() throws IOException {
                        throw new IOException("read failure");
                    }
                };
            }
        };
        return URL.of(URI.create("avrix-test:broken"), handler);
    }

    @SuppressWarnings("deprecation")
    private static URL malformedUrl() throws MalformedURLException {
        return new URL("http", "example.com", "/invalid path.txt");
    }

    private static URL flakyCodeSourceUrl(byte[] classBytes) throws MalformedURLException {
        AtomicInteger opens = new AtomicInteger();
        URLStreamHandler handler = new URLStreamHandler() {
            /**
             * Supplies class bytes on the first connection and rejects later connections.
             *
             * @param url resource address for the connection
             * @return the first connection serving the supplied class bytes
             * @throws IOException if a connection was already opened
             */
            @Override
            protected URLConnection openConnection(URL url) throws IOException {
                if (opens.incrementAndGet() == 1) {
                    return new URLConnection(url) {
                        /**
                         * Accepts connection requests without performing I/O.
                         */
                        @Override
                        public void connect() {
                        }

                        /**
                         * Opens a fresh stream over the supplied class bytes.
                         *
                         * @return an in-memory class stream
                         */
                        @Override
                        public InputStream getInputStream() {
                            return new ByteArrayInputStream(classBytes);
                        }
                    };
                }
                throw new IOException("code source connection failure");
            }
        };
        return URL.of(URI.create("avrix-test:class"), handler);
    }

    @SuppressWarnings("deprecation")
    private static URL rawCharacterJarUrl(
            byte[] classBytes, URL jarFileUrl, AtomicInteger opens) throws MalformedURLException {
        URLStreamHandler handler = new URLStreamHandler() {
            /**
             * Counts a connection request and exposes the configured archive URL and class bytes.
             *
             * @param url JAR resource address for the connection
             * @return a synthetic JAR connection
             * @throws MalformedURLException if the address is not a valid JAR URL
             */
            @Override
            protected URLConnection openConnection(URL url) throws IOException {
                opens.incrementAndGet();
                return new JarURLConnection(url) {
                    /**
                     * Accepts connection requests without performing I/O.
                     */
                    @Override
                    public void connect() {
                    }

                    /**
                     * Rejects access to an actual archive file.
                     *
                     * @return no archive, because this method always throws
                     * @throws UnsupportedOperationException always because this fixture has no archive
                     */
                    @Override
                    public JarFile getJarFile() {
                        throw new UnsupportedOperationException("test connection does not expose a JAR file");
                    }

                    /**
                     * Returns the archive address supplied to the fixture.
                     *
                     * @return the configured archive URL
                     */
                    @Override
                    public URL getJarFileURL() {
                        return jarFileUrl;
                    }

                    /**
                     * Opens a fresh stream over the supplied class bytes.
                     *
                     * @return an in-memory class stream
                     */
                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(classBytes);
                    }
                };
            }
        };
        String entryName = TargetGameService.class.getName().replace('.', '/') + ".class";
        return new URL("jar", "", -1, "file:/wrong/a[rc]hive.jar!/" + entryName, handler);
    }

    /**
     * Parent loader that fails only for the configured class name and delegates everything else.
     */
    private static final class SelectiveParent extends ClassLoader {

        private final String missingName;
        private final ClassLoader delegate;

        private SelectiveParent(String missingName, ClassLoader delegate) {
            super(delegate);
            this.missingName = missingName;
            this.delegate = delegate;
        }

        /**
         * Rejects the selected class name and delegates all other loads.
         *
         * @param name binary name of the requested class
         * @param resolve resolution request, unused by this fixture
         * @return the class supplied by the delegate
         * @throws ClassNotFoundException if the name is rejected or the delegate cannot load it
         */
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (missingName.equals(name)) {
                throw new ClassNotFoundException(name);
            }
            return delegate.loadClass(name);
        }
    }

    /**
     * Test subclass exposing protected hooks and controllable resource lookup behavior.
     */
    private static final class TestableKnotClassLoader extends KnotClassLoader {

        private URL resourceOverride;
        private Enumeration<URL> collisionResources;
        private IOException collisionFailure;
        private int collisionLookups;
        private CountDownLatch packageDefinitionEntered;
        private CountDownLatch releasePackageDefinition;
        private final AtomicInteger packageDefinitionConflicts = new AtomicInteger();

        private TestableKnotClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        private TestableKnotClassLoader(URL[] urls, ClassLoader parent, ClassLoadingPolicy policy) {
            super(urls, parent, policy);
        }

        private String resolveLibrary(String libName) {
            return findLibrary(libName);
        }

        private Class<?> loadResolved(String name) throws ClassNotFoundException {
            return loadClass(name, true);
        }

        private Class<?> findClassDirect(String name) throws ClassNotFoundException {
            return findClass(name);
        }

        private Package defineWinningPackage(String name) {
            return super.definePackage(name, null, null, null, null, null, null, null);
        }

        /**
         * Returns the configured resource override or performs normal resource lookup.
         *
         * @param name resource path to locate
         * @return the override, the located resource, or {@code null} if absent
         */
        @Override
        public URL findResource(String name) {
            return resourceOverride != null ? resourceOverride : super.findResource(name);
        }

        /**
         * Returns configured collision resources or delegates lookup unless failure is configured.
         *
         * @param name resource path to locate
         * @return the configured or normally discovered resource enumeration
         * @throws IOException if a lookup failure is configured or delegated lookup fails
         */
        @Override
        public Enumeration<URL> findResources(String name) throws IOException {
            collisionLookups++;
            if (collisionFailure != null) {
                throw collisionFailure;
            }
            return collisionResources != null ? collisionResources : super.findResources(name);
        }

        /**
         * Allows another thread to win a package definition before this contender resumes.
         *
         * @param name package name
         * @param specTitle specification title, or {@code null}
         * @param specVersion specification version, or {@code null}
         * @param specVendor specification vendor, or {@code null}
         * @param implTitle implementation title, or {@code null}
         * @param implVersion implementation version, or {@code null}
         * @param implVendor implementation vendor, or {@code null}
         * @param sealBase sealing URL, or {@code null} for an unsealed package
         * @return the newly defined package
         * @throws IllegalArgumentException if the package is already defined
         * @throws IllegalStateException if the competing definition does not complete in time
         * @throws NullPointerException if {@code name} is {@code null}
         */
        @Override
        protected Package definePackage(String name, String specTitle, String specVersion,
                                        String specVendor, String implTitle, String implVersion,
                                        String implVendor, URL sealBase) {
            if (packageDefinitionEntered != null) {
                packageDefinitionEntered.countDown();
                try {
                    if (!releasePackageDefinition.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Competing package definition did not finish");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Package definition interrupted", interrupted);
                }
            }
            try {
                return super.definePackage(name, specTitle, specVersion, specVendor,
                        implTitle, implVersion, implVendor, sealBase);
            } catch (IllegalArgumentException conflict) {
                packageDefinitionConflicts.incrementAndGet();
                throw conflict;
            }
        }
    }

    /**
     * Exercises enabled collision diagnostics in a JVM with an independently initialized loader.
     */
    public static final class CollisionProbe {
        private CollisionProbe() {
        }

        /**
         * Verifies the configured diagnostics hook and that it cannot change the resource winner.
         *
         * @param args temporary directory and diagnostics scenario
         * @throws Exception if fixture creation or resource lookup fails
         */
        public static void main(String[] args) throws Exception {
            Path resources = Files.createDirectories(Path.of(args[0]).resolve("resources"));
            Path file = resources.resolve("shared").resolve("data.txt");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "data");
            URL expected = file.toUri().toURL();
            Logger logger = (Logger) LoggerFactory.getLogger(KnotClassLoader.class);
            Level previous = logger.getLevel();
            ListAppender<ILoggingEvent> sink = new ListAppender<>();
            sink.start();
            logger.setLevel(Level.TRACE);
            logger.addAppender(sink);
            try (TestableKnotClassLoader loader = new TestableKnotClassLoader(
                    new URL[]{resources.toUri().toURL()}, PARENT)) {
                boolean failure = "failure".equals(args[1]);
                URL malformed = malformedUrl();
                if (failure) {
                    loader.collisionFailure = new IOException("enumeration failure");
                } else {
                    loader.collisionResources = Collections.enumeration(List.of(malformed, expected));
                }
                assertThat(loader.findResource("shared/data.txt")).isEqualTo(expected);
                assertThat(loader.collisionLookups).isEqualTo(1);
                assertThat(loader.findResource("shared/data.txt")).isEqualTo(expected);
                assertThat(loader.collisionLookups).as("diagnostics run once per resource").isEqualTo(1);
                if (failure) {
                    assertThat(sink.list).anySatisfy(event -> {
                        assertThat(event.getFormattedMessage()).contains("Failed to inspect resource collisions");
                        assertThat(event.getThrowableProxy()).isNotNull();
                        assertThat(event.getThrowableProxy().getMessage()).isEqualTo("enumeration failure");
                    });
                } else {
                    assertThat(sink.list).anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getFormattedMessage()).contains("exists in multiple classpath entries",
                                malformed.toExternalForm(), expected.toExternalForm());
                    });
                }
            } finally {
                logger.detachAppender(sink);
                sink.stop();
                logger.setLevel(previous);
            }
        }
    }
}
