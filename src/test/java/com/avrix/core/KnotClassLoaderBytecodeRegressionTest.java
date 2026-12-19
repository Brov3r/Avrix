package com.avrix.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for class indexing, delegation failure, bytecode reads, and cache lifecycle.
 */
@DisplayName("KnotClassLoader bytecode and index regressions")
class KnotClassLoaderBytecodeRegressionTest {

    @TempDir
    private Path tempDir;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should index and load # and % class names through both index paths")
    void shouldIndexEncodedClassNamesOnBothIndexPaths(boolean suppliedEntries) throws Exception {
        String hashName = "weird.Hash#Tag";
        String percentName = "weird.Percent%Name";
        byte[] hashBytes = fixtureClass(hashName, "hash");
        byte[] percentBytes = fixtureClass(percentName, "percent");
        Path jar = writeJar(tempDir.resolve(suppliedEntries ? "supplied.jar" : "scanned.jar"), Map.of(
                entry(hashName), hashBytes,
                entry(percentName), percentBytes));

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            if (suppliedEntries) {
                loader.addURL(jar.toUri().toURL(), true, List.of(entry(hashName), entry(percentName)), false);
            } else {
                loader.addURL(jar.toUri().toURL());
            }

            assertIndexedAndLoaded(loader, hashName, hashBytes, "hash");
            assertIndexedAndLoaded(loader, percentName, percentBytes, "percent");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Should call generateClass once for parent-first and child-first misses")
    void shouldGenerateOnceWhenDelegatedParentMisses(boolean parentFirst) throws Exception {
        String name = parentFirst ? "delegation.fixture.MissingClass" : "ordinary.fixture.MissingClass";
        ClassLoadingPolicy policy = parentFirst
                ? ClassLoadingPolicy.builder().delegateToParent("delegation.fixture.").build()
                : ClassLoadingPolicy.defaults();
        AtomicInteger generateCalls = new AtomicInteger();

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[0], ClassLoader.getPlatformClassLoader(), policy)) {
            loader.setClassTransformer(new ClassTransformer() {
                /**
                 * Returns no transformation for local classes.
                 *
                 * @param className binary name of the class
                 * @param originalBytes original class bytes
                 * @return {@code null} because no transformation is needed
                 */
                @Override
                public byte[] transform(String className, byte[] originalBytes) {
                    return null;
                }

                /**
                 * Counts generation attempts and declines to synthesize the missing class.
                 *
                 * @param className binary name requested after local lookup failure
                 * @return {@code null} because the class is not registered for generation
                 */
                @Override
                public byte[] generateClass(String className) {
                    generateCalls.incrementAndGet();
                    return null;
                }
            });

            assertThatThrownBy(() -> loader.loadClass(name))
                    .isInstanceOf(ClassNotFoundException.class)
                    .hasMessageContaining(name);
            assertThat(generateCalls).hasValue(1);
        }
    }

    @Test
    @DisplayName("Should reuse one cached JarFile for reads and release it on close")
    void shouldReuseCachedJarFileAndReleaseOnClose() throws Exception {
        String firstName = "cached.First";
        String secondName = "cached.Second";
        byte[] firstBytes = fixtureClass(firstName, "first");
        byte[] secondBytes = fixtureClass(secondName, "second");
        Path jar = writeJar(tempDir.resolve("cached.jar"), Map.of(
                entry(firstName), firstBytes,
                entry(secondName), secondBytes));
        KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());

        try {
            URL firstUrl = loader.findResource(entry(firstName));
            URL secondUrl = loader.findResource(entry(secondName));
            assertThat(firstUrl).isNotNull();
            assertThat(secondUrl).isNotNull();

            assertThat(loader.readClassBytes(firstUrl)).isEqualTo(firstBytes);
            Map<?, ?> handles = cachedJarFiles(loader);
            assertThat(handles).hasSize(1);
            Object cachedHandle = handles.values().iterator().next();

            assertThat(loader.readClassBytes(secondUrl)).isEqualTo(secondBytes);
            assertThat(cachedJarFiles(loader)).hasSize(1);
            assertThat(cachedJarFiles(loader).values().iterator().next()).isSameAs(cachedHandle);

            loader.close();
            assertThat(cachedJarFiles(loader)).isEmpty();
            assertThatThrownBy(() -> loader.readClassBytes(firstUrl)).isInstanceOf(IOException.class);
            Files.delete(jar);
        } finally {
            loader.close();
        }
    }

    @Test
    @DisplayName("Should preserve earlier indexed entries and skip new index work after a barrier")
    void shouldPreserveEarlierIndexAfterBarrier() throws Exception {
        String earlyName = "barrier.early.Preserved";
        byte[] earlyBytes = fixtureClass(earlyName, "early");
        Path earlyJar = writeJar(tempDir.resolve("early-indexed.jar"), Map.of(entry(earlyName), earlyBytes));

        String lateName = "barrier.late.Target";
        String lateEntry = entry(lateName);
        Path barrierJar = writeJar(tempDir.resolve("barrier.jar"),
                Map.of(lateEntry, fixtureClass(lateName, "barrier")));
        Path lateJar = writeJar(tempDir.resolve("late.jar"),
                Map.of(lateEntry, fixtureClass(lateName, "late")));

        AbstractCollection<String> unreadEntries = new AbstractCollection<>() {
            /**
             * Reports one supplied entry without exposing it.
             *
             * @return fixture entry count
             */
            @Override
            public int size() {
                return 1;
            }

            /**
             * Rejects iteration because the class index must not be built after a barrier.
             *
             * @return never returns because iteration is forbidden
             * @throws AssertionError always when the indexer iterates after a barrier
             */
            @Override
            public Iterator<String> iterator() {
                throw new AssertionError("Class index must not be built after a barrier");
            }
        };

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            loader.addURL(earlyJar.toUri().toURL());
            URL barrierUrl = barrierJar.toUri().toURL();
            loader.addURL(barrierUrl, false, List.of("placeholder.class"), false);
            loader.addURL(lateJar.toUri().toURL(), true, unreadEntries, false);

            assertThat(loader.findIndexedResource(entry(earlyName))).isNotNull();
            assertThat(loader.findIndexedResource(lateEntry)).isNull();
            Class<?> loaded = loader.loadClass(lateName);
            assertThat(loaded.getClassLoader()).isSameAs(loader);
            assertThat(loaded.getField("ORIGIN").get(null)).isEqualTo("barrier");
            assertThat(loaded.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(barrierUrl);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 1024, 4 * 1024 * 1024, 4 * 1024 * 1024 + 1})
    @DisplayName("Should read JAR entries across direct and streaming size boundaries without altering bytes")
    void shouldReadEntriesAcrossSizeBoundaries(int size) throws Exception {
        String entryName = "sizes/entry-" + size + ".bin";
        byte[] payload = patternedBytes(size);
        Path jar = writeJar(tempDir.resolve("size-" + size + ".jar"), Map.of(entryName, payload));

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            URL resource = loader.findResource(entryName);

            assertThat(resource).isNotNull();
            assertThat(loader.readClassBytes(resource)).isEqualTo(payload);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 3, 8, 10})
    @DisplayName("Should drain entries and preserve actual bytes for any declared size")
    void shouldPreserveActualBytesForDeclaredSize(int declaredSize) throws Exception {
        byte[] actualBytes = {10, 20, 30, 40, 50, 60, 70, 80};
        Path baseJar = writeJar(tempDir.resolve("reported-size.jar"), Map.of("placeholder.txt", new byte[]{0}));
        JarEntry entry = new JarEntry("entry.bin");
        if (declaredSize >= 0) {
            entry.setSize(declaredSize);
        }
        Method method = KnotClassLoader.class.getDeclaredMethod("readEntryBytes", JarFile.class, JarEntry.class);
        method.setAccessible(true);

        try (TrackingJarFile jarFile = new TrackingJarFile(baseJar, actualBytes)) {
            assertThat((byte[]) method.invoke(null, jarFile, entry)).isEqualTo(actualBytes);
            assertThat(jarFile.eofReached).as("entry stream reached EOF").isTrue();
        }
    }

    private static byte[] patternedBytes(int size) {
        byte[] bytes = new byte[size];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) (index * 31 + (index >>> 8) + 7);
        }
        return bytes;
    }

    private static final class TrackingJarFile extends JarFile {
        private final byte[] bytes;
        private boolean eofReached;

        private TrackingJarFile(Path jar, byte[] bytes) throws IOException {
            super(jar.toFile(), false);
            this.bytes = bytes;
        }

        /**
         * Opens a stream over the configured fixture bytes instead of the real entry data.
         *
         * @param entry entry whose stream is requested
         * @return stream over the configured fixture bytes
         */
        @Override
        public InputStream getInputStream(ZipEntry entry) {
            return new InputStream() {
                private int position;

                /**
                 * Reads the next configured byte and records when the stream reaches EOF.
                 *
                 * @return next byte, or {@code -1} at the end of the configured data
                 */
                @Override
                public int read() {
                    if (position >= bytes.length) {
                        eofReached = true;
                        return -1;
                    }
                    return bytes[position++] & 0xff;
                }
            };
        }
    }

    private static void assertIndexedAndLoaded(
            KnotClassLoader loader, String name, byte[] expectedBytes, String marker) throws Exception {
        String resource = entry(name);
        URL indexed = loader.findIndexedResource(resource);
        assertThat(indexed).isNotNull();
        assertThat(loader.readClassBytes(indexed)).isEqualTo(expectedBytes);
        Class<?> loaded = loader.loadClass(name);
        assertThat(loaded.getClassLoader()).isSameAs(loader);
        assertThat(loaded.getField("ORIGIN").get(null)).isEqualTo(marker);
    }

    private static String entry(String className) {
        return className.replace('.', '/') + ".class";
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
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
        return jar;
    }

    private static Map<?, ?> cachedJarFiles(KnotClassLoader loader) throws Exception {
        Field field = KnotClassLoader.class.getDeclaredField("cachedJarFiles");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(loader);
    }
}
