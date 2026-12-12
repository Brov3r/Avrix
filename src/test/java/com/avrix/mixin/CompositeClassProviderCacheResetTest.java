package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the composite bytecode cache keeps unrelated entries across classpath changes.
 */
class CompositeClassProviderCacheResetTest {
    private static final String FIRST_CLASS = CompositeClassProviderCacheResetTest.class.getName();
    private static final String SECOND_CLASS = "org.slf4j.Logger";

    /**
     * Adds empty classpath entries and verifies that unrelated cached classes survive.
     *
     * @param tempDir temporary directory for empty JARs
     * @throws Exception if bytecode lookup or archive creation fails
     */
    @Test
    void shouldPreserveUnrelatedCachedClassesAcrossClasspathChanges(@TempDir Path tempDir) throws Exception {
        Path firstJar = createEmptyJar(tempDir.resolve("first.jar"));
        Path secondJar = createEmptyJar(tempDir.resolve("second.jar"));

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            byte[] first = provider.getClass(FIRST_CLASS);
            byte[] second = provider.getClass(SECOND_CLASS);
            assertThat(first).isNotEmpty();
            assertThat(second).isNotEmpty();

            long versionBeforeFirstAdd = loader.getClasspathVersion();
            loader.addURL(firstJar.toUri().toURL(), false);
            assertThat(loader.getClasspathVersion()).isEqualTo(versionBeforeFirstAdd + 1);

            assertThat(provider.getClass(FIRST_CLASS)).isSameAs(first);
            assertThat(provider.getClass(SECOND_CLASS)).isSameAs(second);

            long versionBeforeSecondAdd = loader.getClasspathVersion();
            loader.addURL(secondJar.toUri().toURL(), false);
            assertThat(loader.getClasspathVersion()).isEqualTo(versionBeforeSecondAdd + 1);

            assertThat(provider.getClass(SECOND_CLASS)).isSameAs(second);
            assertThat(provider.getClass(FIRST_CLASS)).isSameAs(first);
        }
    }

    private static Path createEmptyJar(Path path) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            jar.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jar.write("Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        return path;
    }
}
