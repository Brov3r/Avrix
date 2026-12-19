package com.avrix.mixin;

import com.avrix.core.ClassLoadingPolicy;
import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Counts resource probes while exercising real bytecode reads and unreadable-resource fallback.
 */
class CompositeClassProviderLazyLookupTest {

    private static final String NAME = "lookup.optimized.Probe";
    private static final String RESOURCE = NAME.replace('.', '/') + ".class";

    @TempDir
    private Path directory;

    @Test
    void shouldAvoidParentProbesForLocalHitsAndSourceRevalidation() throws Exception {
        byte[] bytes = fixture("local");
        Path local = write("local", bytes);
        try (CountingParent parent = new CountingParent(new URL[0]);
                CountingKnot loader = loader(local, parent, ClassLoadingPolicy.defaults())) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            byte[] cached = provider.getClass(NAME);
            assertThat(cached).isEqualTo(bytes);
            loader.addURL(Files.createDirectories(directory.resolve("unrelated")).toUri().toURL(), false);
            assertThat(provider.getClass(NAME)).isSameAs(cached);
            assertThat(parent.lookups).isZero();
            assertThat(loader.localLookups).isEqualTo(2);
        }
    }

    @Test
    void shouldAvoidAllLocalProbesWhenDelegatedParentIsReadable() throws Exception {
        byte[] expected = fixture("parent");
        Path parentRoot = write("parent", expected);
        Path local = write("local", fixture("local"));
        try (CountingParent parent = new CountingParent(new URL[]{parentRoot.toUri().toURL()});
                CountingKnot loader = loader(local, parent, delegatedPolicy())) {
            assertThat(new CompositeClassProvider(loader).getClass(NAME)).isEqualTo(expected);
            assertThat(parent.lookups).isEqualTo(1);
            assertThat(loader.indexLookups).isZero();
            assertThat(loader.localLookups).isZero();
        }
    }

    @Test
    void shouldFallBackToParentAfterAnUnreadableLocalUrlIncludingRevalidation() throws Exception {
        byte[] expected = fixture("parent");
        Path parentRoot = write("parent", expected);
        AtomicInteger failedReads = new AtomicInteger();
        try (CountingParent parent = new CountingParent(new URL[]{parentRoot.toUri().toURL()});
                CountingKnot loader = loader(null, parent, ClassLoadingPolicy.defaults())) {
            loader.localOverride = unreadable(failedReads);
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            assertThat(provider.getClass(NAME)).isEqualTo(expected);
            loader.addURL(Files.createDirectories(directory.resolve("unrelated")).toUri().toURL(), false);
            assertThat(provider.getClass(NAME)).isEqualTo(expected);
            assertThat(failedReads.get()).isEqualTo(2);
            assertThat(parent.lookups).isEqualTo(2);
        }
    }

    @Test
    void shouldFallBackToLocalBytesAfterAnUnreadableDelegatedParent() throws Exception {
        byte[] expected = fixture("local");
        Path local = write("local", expected);
        AtomicInteger failedReads = new AtomicInteger();
        try (CountingParent parent = new CountingParent(new URL[0]);
                CountingKnot loader = loader(local, parent, delegatedPolicy())) {
            parent.resourceOverride = unreadable(failedReads);
            assertThat(new CompositeClassProvider(loader).getClass(NAME)).isEqualTo(expected);
            assertThat(failedReads.get()).isEqualTo(1);
            assertThat(parent.lookups).isEqualTo(1);
            assertThat(loader.localLookups).isEqualTo(1);
        }
    }

    @Test
    void shouldReadADuplicateUnreadableUrlOnlyOnce() throws Exception {
        AtomicInteger failedReads = new AtomicInteger();
        URL unreadable = unreadable(failedReads);
        try (CountingParent parent = new CountingParent(new URL[0]);
                CountingKnot loader = loader(null, parent, delegatedPolicy())) {
            parent.resourceOverride = unreadable;
            loader.localOverride = unreadable;
            assertThatThrownBy(() -> new CompositeClassProvider(loader).getClass(NAME))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThat(failedReads.get()).isEqualTo(1);
        }
    }

    @Test
    void shouldNotFallBackFromAnUnreadableInitiatedParentToALocalDuplicate() throws Exception {
        Path parentRoot = write("parent", fixture("parent"));
        Path local = write("local", fixture("local"));
        AtomicInteger failedReads = new AtomicInteger();
        try (CountingParent parent = new CountingParent(new URL[]{parentRoot.toUri().toURL()});
                CountingKnot loader = loader(null, parent, ClassLoadingPolicy.defaults())) {
            assertThat(Class.forName(NAME, false, loader).getClassLoader()).isSameAs(parent);
            loader.addURL(local.toUri().toURL(), false);
            parent.resourceOverride = unreadable(failedReads);
            parent.lookups = 0;
            loader.indexLookups = 0;
            loader.localLookups = 0;

            assertThatThrownBy(() -> new CompositeClassProvider(loader).getClass(NAME))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThat(failedReads.get()).isEqualTo(1);
            assertThat(parent.lookups).isEqualTo(1);
            assertThat(loader.indexLookups).isZero();
            assertThat(loader.localLookups).isZero();
        }
    }

    private static ClassLoadingPolicy delegatedPolicy() {
        return ClassLoadingPolicy.builder().delegateToParent("lookup.optimized").build();
    }

    private static CountingKnot loader(Path local, ClassLoader parent, ClassLoadingPolicy policy) throws Exception {
        URL[] urls = local == null ? new URL[0] : new URL[]{local.toUri().toURL()};
        return new CountingKnot(urls, parent, policy);
    }

    private Path write(String folder, byte[] bytes) throws IOException {
        Path root = directory.resolve(folder);
        Path file = root.resolve(RESOURCE);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        return root;
    }

    private static byte[] fixture(String marker) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, NAME.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, marker).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static URL unreadable(AtomicInteger reads) throws Exception {
        return URL.of(URI.create("unreadable:/Probe.class"), new URLStreamHandler() {
            /**
             * Creates a connection that reports a read failure.
             *
             * @param url fixture resource URL
             * @return failing connection
             */
            @Override
            protected URLConnection openConnection(URL url) {
                return new URLConnection(url) {
                    /**
                     * Marks the fixture connection as connected.
                     */
                    @Override
                    public void connect() {
                        connected = true;
                    }

                    /**
                     * Records a real read attempt before failing.
                     *
                     * @return no stream is returned
                     * @throws IOException always because the resource is unreadable
                     */
                    @Override
                    public InputStream getInputStream() throws IOException {
                        reads.incrementAndGet();
                        throw new IOException("Fixture resource cannot be read");
                    }
                };
            }
        });
    }

    private static final class CountingParent extends URLClassLoader {
        private int lookups;
        private URL resourceOverride;

        private CountingParent(URL[] urls) {
            super(urls, ClassLoader.getPlatformClassLoader());
        }

        /**
         * Counts lookups of the neutral fixture resource.
         *
         * @param name requested resource path
         * @return the configured fixture URL or the ordinary parent resource
         */
        @Override
        public URL getResource(String name) {
            if (name.equals(RESOURCE)) {
                lookups++;
                if (resourceOverride != null) {
                    return resourceOverride;
                }
            }
            return super.getResource(name);
        }
    }

    private static final class CountingKnot extends KnotClassLoader {
        private int indexLookups;
        private int localLookups;
        private URL localOverride;

        private CountingKnot(URL[] urls, ClassLoader parent, ClassLoadingPolicy policy) {
            super(urls, parent, policy);
        }

        /**
         * Counts index probes without changing their result.
         *
         * @param name requested resource path
         * @return indexed URL when available
         */
        @Override
        public URL findIndexedResource(String name) {
            indexLookups++;
            return super.findIndexedResource(name);
        }

        /**
         * Counts local probes and optionally exposes an unreadable fixture.
         *
         * @param name requested resource path
         * @return local fixture URL, or {@code null} when absent
         */
        @Override
        public URL findResource(String name) {
            localLookups++;
            return localOverride != null && name.equals(RESOURCE) ? localOverride : super.findResource(name);
        }
    }
}
