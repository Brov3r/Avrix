package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.service.IClassBytecodeProvider;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies shared bytecode provider publication between Mixin preflight, host lookups, and loader changes.
 */
class MixinHostServiceProviderSharingTest {

    private static final String SHARED_MIXIN = "avrixverify.sharedprovider.SharedMixin";
    private static final String SHARED_TARGET = "avrixverify.sharedtarget.ValidTarget";

    @Test
    void shouldReadMixinBytecodeOnceAcrossPreflightAndHostProvider(@TempDir Path tempDir) throws Exception {
        Path mixinDir = writeClass(
                tempDir.resolve("shared-mixin"),
                SHARED_MIXIN,
                mixinClassBytes(SHARED_MIXIN, SHARED_TARGET));
        KnotClassLoader previous = MixinHostService.classLoader();
        try (CountingKnotClassLoader loader = new CountingKnotClassLoader(
                new URL[]{mixinDir.toUri().toURL()}, getClass().getClassLoader())) {
            MixinHostService service = new MixinHostService();
            IClassBytecodeProvider serviceProvider = service.getBytecodeProvider();
            MixinTransformer transformer = new MixinTransformer(loader);
            loader.resetReads();

            transformer.validateMixins(List.of(SHARED_MIXIN));
            assertThat(loader.reads()).isEqualTo(1);

            ClassNode internalNode = serviceProvider.getClassNode(SHARED_MIXIN.replace('.', '/'));
            assertThat(internalNode.name).isEqualTo(SHARED_MIXIN.replace('.', '/'));
            assertThat(loader.reads()).isEqualTo(1);

            ClassNode binaryNode = serviceProvider.getClassNode(SHARED_MIXIN);
            assertThat(binaryNode.name).isEqualTo(SHARED_MIXIN.replace('.', '/'));
            assertThat(loader.reads()).isEqualTo(1);
        } finally {
            restoreBinding(previous);
        }
    }

    @Test
    void shouldKeepServiceProviderDynamicAcrossLoaderAndUrlChanges(@TempDir Path tempDir) throws Exception {
        String name = "avrixverify.dynamic.SharedClass";
        String lateName = "avrixverify.dynamic.LateClass";
        Path firstDir = writeClass(tempDir.resolve("loader-one"), name, classWithMarker(name, "first"));
        Path secondDir = writeClass(tempDir.resolve("loader-two"), name, classWithMarker(name, "second"));
        Path lateDir = writeClass(tempDir.resolve("late-url"), lateName, classWithMarker(lateName, "late"));
        KnotClassLoader previous = MixinHostService.classLoader();
        try (CountingKnotClassLoader firstLoader = new CountingKnotClassLoader(
                new URL[]{firstDir.toUri().toURL()}, getClass().getClassLoader());
                CountingKnotClassLoader secondLoader = new CountingKnotClassLoader(
                        new URL[]{secondDir.toUri().toURL()}, getClass().getClassLoader())) {
            MixinHostService service = new MixinHostService();
            IClassBytecodeProvider serviceProvider = service.getBytecodeProvider();
            assertThat(serviceProvider).isNotNull().isInstanceOf(CompositeClassProvider.class);
            assertThatThrownBy(() -> serviceProvider.getClassNode(name))
                    .isInstanceOf(ClassNotFoundException.class);

            CompositeClassProvider firstProvider = MixinHostService.configure(firstLoader);
            assertThat(MixinHostService.configure(firstLoader)).isSameAs(firstProvider);
            assertThat(serviceProvider).isNotSameAs(firstProvider);
            assertThat(origin(serviceProvider.getClassNode(name))).isEqualTo("first");
            assertThat(firstLoader.reads()).isEqualTo(1);
            assertThat(origin(firstProvider.getClassNode(name))).isEqualTo("first");
            assertThat(firstLoader.reads()).isEqualTo(1);

            CompositeClassProvider secondProvider = MixinHostService.configure(secondLoader);
            assertThat(secondProvider).isNotSameAs(firstProvider);
            assertThat(origin(serviceProvider.getClassNode(name))).isEqualTo("second");
            assertThat(secondLoader.reads()).isEqualTo(1);
            assertThat(origin(firstProvider.getClassNode(name))).isEqualTo("first");
            assertThat(firstLoader.reads()).isEqualTo(1);

            secondLoader.resetReads();
            assertThatThrownBy(() -> serviceProvider.getClassNode(lateName))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThat(secondLoader.reads()).isZero();
            secondLoader.addURL(lateDir.toUri().toURL());
            assertThat(origin(serviceProvider.getClassNode(lateName))).isEqualTo("late");
            assertThat(secondLoader.reads()).isEqualTo(1);
            assertThat(origin(serviceProvider.getClassNode(lateName))).isEqualTo("late");
            assertThat(secondLoader.reads()).isEqualTo(1);
            assertThat(origin(serviceProvider.getClassNode(name))).isEqualTo("second");
            assertThat(secondLoader.reads()).isEqualTo(1);
        } finally {
            restoreBinding(previous);
        }
    }

    @Test
    void shouldNormalizeInternalNamesInHostClassTracker(@TempDir Path tempDir) throws Exception {
        String name = "avrixverify.tracker.NormalizedClass";
        String internalName = name.replace('.', '/');
        Path trackerDir = writeClass(tempDir.resolve("tracker"), name, classWithMarker(name, "loaded"));
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{trackerDir.toUri().toURL()}, getClass().getClassLoader())) {
            MixinHostClassTracker tracker = new MixinHostClassTracker(() -> loader);

            tracker.registerInvalidClass(internalName);
            assertThat(tracker.getClassRestrictions(name)).isNotEmpty();
            assertThat(tracker.getClassRestrictions(internalName)).isNotEmpty();
            assertThat(tracker.isClassLoaded(name)).isFalse();
            assertThat(tracker.isClassLoaded(internalName)).isFalse();

            assertThat(Class.forName(name, false, loader).getClassLoader()).isSameAs(loader);
            assertThat(tracker.isClassLoaded(name)).isTrue();
            assertThat(tracker.isClassLoaded(internalName)).isTrue();
        }
    }

    private static void restoreBinding(KnotClassLoader previous) {
        if (previous != null) {
            MixinHostService.configure(previous);
        }
    }

    private static Object origin(ClassNode node) {
        return node.fields.stream()
                .filter(field -> "ORIGIN".equals(field.name))
                .findFirst()
                .orElseThrow()
                .value;
    }

    private static byte[] mixinClassBytes(String className, String target) {
        String internalName = className.replace('.', '/');
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                internalName, null, "java/lang/Object", null);
        AnnotationVisitor mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        AnnotationVisitor targets = mixin.visitArray("targets");
        targets.visit(null, target);
        targets.visitEnd();
        mixin.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] classWithMarker(String name, String marker) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "ORIGIN", "Ljava/lang/String;", null, marker).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private Path writeClass(Path root, String className, byte[] bytes) throws IOException {
        Path file = root.resolve(className.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        return root;
    }

    private static final class CountingKnotClassLoader extends KnotClassLoader {
        private final AtomicInteger reads = new AtomicInteger();

        private CountingKnotClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        /**
         * Counts local class resource reads before delegating to the loader.
         *
         * @param resource resource URL to read
         * @return raw class bytes
         * @throws IOException if the resource cannot be read
         */
        @Override
        public byte[] readClassBytes(URL resource) throws IOException {
            reads.incrementAndGet();
            return super.readClassBytes(resource);
        }

        private int reads() {
            return reads.get();
        }

        private void resetReads() {
            reads.set(0);
        }
    }
}
