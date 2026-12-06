package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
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
     * @throws Exception if reflection or archive creation fails
     */
    @Test
    void shouldPreserveUnrelatedCachedClassesAcrossClasspathChanges(@TempDir Path tempDir) throws Exception {
        Path firstJar = createEmptyJar(tempDir.resolve("first.jar"));
        Path secondJar = createEmptyJar(tempDir.resolve("second.jar"));

        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            provider.getClass(FIRST_CLASS);
            provider.getClass(SECOND_CLASS);

            CacheView initial = snapshot(provider);
            assertThat(initial.size()).isEqualTo(2);
            assertThat(initial.classes()).containsKeys(FIRST_CLASS, SECOND_CLASS);

            long versionBeforeFirstAdd = loader.getClasspathVersion();
            loader.addURL(firstJar.toUri().toURL(), false);
            assertThat(loader.getClasspathVersion()).isEqualTo(versionBeforeFirstAdd + 1);

            provider.getClass(FIRST_CLASS);
            CacheView afterFirstAdd = snapshot(provider);
            assertThat(afterFirstAdd.classes())
                    .as("unrelated cached classes must survive an empty classpath addition")
                    .containsKeys(FIRST_CLASS, SECOND_CLASS);
            assertThat(initial.size()).isEqualTo(2);

            long versionBeforeSecondAdd = loader.getClasspathVersion();
            loader.addURL(secondJar.toUri().toURL(), false);
            assertThat(loader.getClasspathVersion()).isEqualTo(versionBeforeSecondAdd + 1);

            provider.getClass(SECOND_CLASS);
            CacheView afterSecondAdd = snapshot(provider);
            assertThat(afterSecondAdd.classes()).containsKeys(FIRST_CLASS, SECOND_CLASS);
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

    private static CacheView snapshot(CompositeClassProvider provider) throws Exception {
        Field field = CompositeClassProvider.class.getDeclaredField("currentSnapshot");
        field.setAccessible(true);
        Object snapshot = field.get(provider);

        Method classesMethod = snapshot.getClass().getDeclaredMethod("classes");
        classesMethod.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, ?> classes = (Map<String, ?>) classesMethod.invoke(snapshot);
        return new CacheView(snapshot, classes);
    }

    /**
     * Reflected view of one composite provider cache generation.
     *
     * @param snapshot snapshot object identity
     * @param classes  bytecode cache owned by the snapshot
     */
    private record CacheView(Object snapshot, Map<String, ?> classes) {

        private int size() {
            return classes.size();
        }
    }
}
