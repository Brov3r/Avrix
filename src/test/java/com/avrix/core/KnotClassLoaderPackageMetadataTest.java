package com.avrix.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies package manifest attributes and standard sealing constraints.
 */
class KnotClassLoaderPackageMetadataTest {

    @TempDir
    private Path directory;

    @Test
    void shouldPreserveMainAttributesAndPackageOverrides() throws Exception {
        Manifest manifest = manifest(false);
        Attributes main = manifest.getMainAttributes();
        main.putValue("Specification-Title", "Main specification");
        main.putValue("Specification-Version", "2.0");
        main.putValue("Specification-Vendor", "Specification vendor");
        main.putValue("Implementation-Title", "Main implementation");
        main.putValue("Implementation-Version", "9.8.7");
        main.putValue("Implementation-Vendor", "Implementation vendor");
        Attributes overrides = new Attributes();
        overrides.putValue("Implementation-Version", "3.2.1");
        overrides.putValue("Sealed", "true");
        manifest.getEntries().put("loading/metadata/", overrides);
        URL url = jar("metadata.jar", manifest, "loading.metadata.Probe").toUri().toURL();

        try (URLClassLoader standard = new URLClassLoader(new URL[]{url}, ClassLoader.getPlatformClassLoader());
                KnotClassLoader loader = new KnotClassLoader(new URL[]{url}, ClassLoader.getPlatformClassLoader())) {
            Package expected = standard.loadClass("loading.metadata.Probe").getPackage();
            Package actual = loader.loadClass("loading.metadata.Probe").getPackage();
            assertThat(actual.getSpecificationTitle()).isEqualTo(expected.getSpecificationTitle());
            assertThat(actual.getSpecificationVersion()).isEqualTo(expected.getSpecificationVersion());
            assertThat(actual.getSpecificationVendor()).isEqualTo(expected.getSpecificationVendor());
            assertThat(actual.getImplementationTitle()).isEqualTo(expected.getImplementationTitle());
            assertThat(actual.getImplementationVersion()).isEqualTo("3.2.1");
            assertThat(actual.getImplementationVendor()).isEqualTo(expected.getImplementationVendor());
            assertThat(actual.isSealed(url)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldRejectSplitSealedPackagesAndLateSealing(boolean firstSealed) throws Exception {
        URL first = jar("first.jar", manifest(firstSealed), "loading.sealing.First").toUri().toURL();
        URL second = jar("second.jar", manifest(true), "loading.sealing.Second").toUri().toURL();
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{first, second}, ClassLoader.getPlatformClassLoader())) {
            loader.loadClass("loading.sealing.First");
            assertThatThrownBy(() -> loader.loadClass("loading.sealing.Second"))
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void shouldAllowClassesFromTheSameSealedArchive() throws Exception {
        URL url = jar("sealed.jar", manifest(true), "loading.same.First", "loading.same.Second").toUri().toURL();
        try (KnotClassLoader loader = new KnotClassLoader(new URL[]{url}, ClassLoader.getPlatformClassLoader())) {
            Class<?> first = loader.loadClass("loading.same.First");
            Class<?> second = loader.loadClass("loading.same.Second");
            assertThat(first.getPackage()).isSameAs(second.getPackage());
            assertThat(first.getPackage().isSealed(url)).isTrue();
        }
    }

    @Test
    void shouldRecheckSealingAfterConcurrentPackageDefinition() throws Exception {
        URL first = jar("first.jar", manifest(true), "loading.concurrent.First").toUri().toURL();
        URL second = jar("second.jar", manifest(true), "loading.concurrent.Second").toUri().toURL();
        ExecutorService executor = Executors.newFixedThreadPool(2, Thread.ofVirtual().factory());
        try (KnotClassLoader loader = new RacingPackageLoader(new URL[]{first, second})) {
            try {
                Future<Object> firstResult = executor.submit(() -> loadOrReject(loader, "loading.concurrent.First"));
                Future<Object> secondResult = executor.submit(() -> loadOrReject(loader, "loading.concurrent.Second"));
                List<Object> results = List.of(firstResult.get(10, TimeUnit.SECONDS),
                        secondResult.get(10, TimeUnit.SECONDS));
                assertThat(results.stream().filter(Class.class::isInstance).count()).isEqualTo(1);
                assertThat(results.stream().filter(SecurityException.class::isInstance).count()).isEqualTo(1);
                Class<?> winner = (Class<?>) results.stream().filter(Class.class::isInstance).findFirst().orElseThrow();
                assertThat(winner.getPackage().isSealed(
                        winner.getProtectionDomain().getCodeSource().getLocation())).isTrue();
                SecurityException rejection = (SecurityException) results.stream()
                        .filter(SecurityException.class::isInstance).findFirst().orElseThrow();
                assertThat(rejection).hasMessageContaining("Sealing");
            } finally {
                executor.shutdownNow();
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).as("package loader cleanup").isTrue();
            }
        }
    }

    private static Object loadOrReject(KnotClassLoader loader, String name) throws ClassNotFoundException {
        try {
            return loader.loadClass(name);
        } catch (SecurityException rejected) {
            return rejected;
        }
    }

    private Path jar(String file, Manifest manifest, String... names) throws Exception {
        Path path = directory.resolve(file);
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            for (String name : names) {
                output.putNextEntry(new JarEntry(name.replace('.', '/') + ".class"));
                output.write(fixture(name));
                output.closeEntry();
            }
        }
        return path;
    }

    private static Manifest manifest(boolean sealed) {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Sealed", Boolean.toString(sealed));
        return manifest;
    }

    private static byte[] fixture(String name) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static final class RacingPackageLoader extends KnotClassLoader {
        private final CyclicBarrier barrier = new CyclicBarrier(2);

        static {
            registerAsParallelCapable();
        }

        private RacingPackageLoader(URL[] urls) {
            super(urls, ClassLoader.getPlatformClassLoader());
        }

        /**
         * Makes both class-loading threads attempt their first package definition together.
         *
         * @param name package being defined
         * @param specTitle specification title from the manifest
         * @param specVersion specification version from the manifest
         * @param specVendor specification vendor from the manifest
         * @param implTitle implementation title from the manifest
         * @param implVersion implementation version from the manifest
         * @param implVendor implementation vendor from the manifest
         * @param sealBase source archive used to seal the package
         * @return the newly defined package
         * @throws IllegalStateException if the competing definition does not reach the barrier
         * @throws IllegalArgumentException if the competing thread has already defined the package
         */
        @Override
        protected Package definePackage(String name, String specTitle, String specVersion, String specVendor,
                                        String implTitle, String implVersion, String implVendor, URL sealBase) {
            if (name.equals("loading.concurrent")) {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Package definition was interrupted", interrupted);
                } catch (Exception failure) {
                    throw new IllegalStateException("Concurrent package definition did not arrive", failure);
                }
            }
            return super.definePackage(name, specTitle, specVersion, specVendor,
                    implTitle, implVersion, implVendor, sealBase);
        }
    }
}
