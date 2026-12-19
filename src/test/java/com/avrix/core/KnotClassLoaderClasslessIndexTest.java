package com.avrix.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that only proven classless archives may be ignored as class-index barriers.
 */
class KnotClassLoaderClasslessIndexTest {

    private static final String NAME = "index.classless.Probe";
    private static final String RESOURCE = NAME.replace('.', '/') + ".class";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void shouldKeepLaterClassIndexedAfterAVerifiedClasslessArchive(int mode) throws Exception {
        Path metadata = jar("metadata.jar", manifest(), Map.of("metadata.yml", new byte[]{1}));
        Path classes = jar("classes.jar", manifest(), Map.of(RESOURCE, fixture("indexed")));
        try (KnotClassLoader loader = loader()) {
            switch (mode) {
                case 0 -> loader.addURL(metadata.toUri().toURL(), false);
                case 1 -> loader.addURL(metadata.toUri().toURL(), false, List.of());
                case 2 -> loader.addURL(metadata.toUri().toURL(), false, List.of(), false);
                case 3 -> loader.addURL(metadata.toUri().toURL(), true, List.of());
                default -> throw new IllegalArgumentException("Unexpected registration mode: " + mode);
            }
            loader.addURL(classes.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNotNull();
            assertWinner(loader, classes, "indexed");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldNotTrustAnEmptySuppliedIndexWhenTheArchiveContainsClasses(boolean index) throws Exception {
        Path first = jar("first.jar", manifest(), Map.of(RESOURCE, fixture("first")));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(first.toUri().toURL(), index, List.of(), false);
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, first, "first");
        }
    }

    @Test
    void shouldPreserveEarlierWinnerWhenANonemptyIndexOmitsIt() throws Exception {
        String other = "index/classless/Other.class";
        Path first = jar("first.jar", manifest(), Map.of(RESOURCE, fixture("first"), other, new byte[]{1}));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(first.toUri().toURL(), true, List.of(other));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findResource(RESOURCE)).isEqualTo(loader.findResources(RESOURCE).nextElement());
            assertWinner(loader, first, "first");
        }
    }

    @Test
    void shouldNotTrustAProvidedListWhoseEntriesAreAllExcludedFromTheIndex() throws Exception {
        Path first = jar("first.jar", manifest(), Map.of(RESOURCE, fixture("first")));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(first.toUri().toURL(), true, List.of("module-info.class", "META-INF/ignored.class"));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, first, "first");
        }
    }

    @Test
    void shouldKeepManifestClasspathDependenciesAheadOfIndexedClasses() throws Exception {
        Manifest manifest = manifest();
        manifest.getMainAttributes().putValue("Class-Path", "dependency.jar");
        Path metadata = jar("metadata.jar", manifest, Map.of());
        Path dependency = jar("dependency.jar", manifest(), Map.of(RESOURCE, fixture("dependency")));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), false, List.of(), false);
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, dependency, "dependency");
        }
    }

    @Test
    void shouldKeepAClasslessMultiReleaseArchiveAsABarrier() throws Exception {
        Manifest manifest = manifest();
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        Path metadata = jar("multi-release.jar", manifest, Map.of());
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), false, List.of(), false);
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, last, "last");
        }
    }

    @Test
    void shouldRespectAnExplicitMultiReleaseHintEvenForAnEmptyArchive() throws Exception {
        Path metadata = jar("hinted.jar", manifest(), Map.of());
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), false, List.of(), true);
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, last, "last");
        }
    }

    @Test
    void shouldNotTreatAnInitiallyEmptyDirectoryAsClassless() throws Exception {
        Path first = Files.createDirectories(directory.resolve("classes"));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(first.toUri().toURL(), false, List.of());
            Path file = first.resolve(RESOURCE);
            Files.createDirectories(file.getParent());
            Files.write(file, fixture("directory"));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            Class<?> actual = loader.loadClass(NAME);
            assertThat(actual.getField("ORIGIN").get(null)).isEqualTo("directory");
            assertThat(actual.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(file.toUri().toURL());
        }
    }

    @Test
    void shouldKeepTheBarrierWhenArchiveInspectionFails() throws Exception {
        Path invalid = directory.resolve("invalid.jar");
        Files.writeString(invalid, "not a ZIP archive");
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(invalid.toUri().toURL(), false, List.of());
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, last, "last");
        }
    }

    @Test
    void shouldNotInferClasslessnessFromAFailedIndexBuild() throws Exception {
        Path metadata = jar("metadata.jar", manifest(), Map.of());
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), true, List.of("invalid%class.class"));
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, last, "last");
        }
    }

    @Test
    void shouldKeepClassLikeDirectoryResourcesAsABarrier() throws Exception {
        Path metadata = jar("directory-entry.jar", manifest(), Map.of(RESOURCE + "/", new byte[0]));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (URLClassLoader standard = new URLClassLoader(
                new URL[]{metadata.toUri().toURL(), last.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
                KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), false, List.of());
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertThat(loader.findResource(RESOURCE)).isEqualTo(standard.findResource(RESOURCE));
        }
    }

    @Test
    void shouldNotInferClasslessnessForAnArchiveWithAJarIndex() throws Exception {
        Path metadata = jar("indexed.jar", manifest(),
                Map.of("META-INF/INDEX.LIST", "JarIndex-Version: 1.0\n\n".getBytes(StandardCharsets.UTF_8)));
        Path last = jar("last.jar", manifest(), Map.of(RESOURCE, fixture("last")));
        try (KnotClassLoader loader = loader()) {
            loader.addURL(metadata.toUri().toURL(), false, List.of());
            loader.addURL(last.toUri().toURL());
            assertThat(loader.findIndexedResource(RESOURCE)).isNull();
            assertWinner(loader, last, "last");
        }
    }

    private static KnotClassLoader loader() {
        return new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader());
    }

    private static void assertWinner(KnotClassLoader loader, Path jar, String marker) throws Exception {
        Class<?> actual = loader.loadClass(NAME);
        assertThat(actual.getField("ORIGIN").get(null)).isEqualTo(marker);
        assertThat(actual.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(jar.toUri().toURL());
    }

    private Path jar(String file, Manifest manifest, Map<String, byte[]> entries) throws Exception {
        Path path = directory.resolve(file);
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
        return path;
    }

    private static Manifest manifest() {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        return manifest;
    }

    private static byte[] fixture(String marker) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, NAME.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, marker).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
