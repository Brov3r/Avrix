package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies bytecode identity after the JVM binds a class to a defining loader.
 */
class CompositeClassProviderInitiatedClassTest {

    @TempDir
    private Path directory;

    @Test
    void shouldKeepInitiatedParentDefinitionAfterLocalClasspathAddition() throws Exception {
        String name = "loading.binding.ParentBound";
        byte[] parentBytes = fixture(name, "PARENT_FIELD");
        byte[] localBytes = fixture(name, "CHILD_FIELD");
        Path parentRoot = write("parent", name, parentBytes);
        Path localRoot = write("local", name, localBytes);
        try (URLClassLoader parent = new URLClassLoader(
                new URL[]{parentRoot.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
                KnotClassLoader loader = new KnotClassLoader(new URL[0], parent)) {
            CompositeClassProvider warm = new CompositeClassProvider(loader);
            assertThat(warm.getClass(name)).isEqualTo(parentBytes);
            Class<?> actual = Class.forName(name, false, loader);
            assertThat(actual.getClassLoader()).isSameAs(parent);
            loader.addURL(localRoot.toUri().toURL());

            assertThat(loader.loadClass(name)).isSameAs(actual);
            assertThat(warm.getClass(name)).isEqualTo(parentBytes);
            assertThat(new CompositeClassProvider(loader).getClassNode(name).fields)
                    .extracting(field -> field.name).containsExactly("PARENT_FIELD");
            assertThat(loader.getResource(resource(name))).isEqualTo(parent.getResource(resource(name)));
            assertThat(loader.findResource(resource(name)))
                    .isEqualTo(localRoot.resolve(resource(name)).toUri().toURL());
        }
    }

    @Test
    void shouldKeepLocallyDefinedBytesWhenParentHasADuplicate() throws Exception {
        String name = "loading.binding.LocalBound";
        byte[] parentBytes = fixture(name, "PARENT_FIELD");
        byte[] localBytes = fixture(name, "LOCAL_FIELD");
        Path parentRoot = write("parent", name, parentBytes);
        Path localRoot = write("local", name, localBytes);
        try (URLClassLoader parent = new URLClassLoader(
                new URL[]{parentRoot.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
                KnotClassLoader loader = new KnotClassLoader(new URL[]{localRoot.toUri().toURL()}, parent)) {
            CompositeClassProvider provider = new CompositeClassProvider(loader);
            assertThat(provider.getClass(name)).isEqualTo(localBytes);
            assertThat(Class.forName(name, false, loader).getClassLoader()).isSameAs(loader);
            assertThat(provider.getClass(name)).isEqualTo(localBytes);
            assertThat(loader.getResource(resource(name))).isEqualTo(localRoot.resolve(resource(name)).toUri().toURL());
        }
    }

    private Path write(String folder, String name, byte[] bytes) throws Exception {
        Path root = Files.createDirectories(directory.resolve(folder));
        Path file = root.resolve(resource(name));
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        return root;
    }

    private static String resource(String name) {
        return name.replace('.', '/') + ".class";
    }

    private static byte[] fixture(String name, String field) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC, field, "I", null, null).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
