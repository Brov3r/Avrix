package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixins;
import test.mixin.performance.shared.FirstReuseMixin;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies reverse package validation against registered target package prefixes.
 */
class MixinPackageIndexValidationTest {

    @Test
    void shouldRejectRegisteredTargetInsideNewAncestorMixinPackage(@TempDir Path tempDir) throws Exception {
        String oldMixin = FirstReuseMixin.class.getName();
        String registeredTarget = "test.game.PlainGameService";
        String newMixin = "test.ReviewIndexMixin";
        writeMixin(tempDir, newMixin, "outside.SafeTarget");

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            transformer.addMixin(oldMixin);
            int configurations = Mixins.getConfigs().size();

            assertThatThrownBy(() -> transformer.validateMixins(List.of(newMixin)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Registered target [" + registeredTarget + "]")
                    .hasMessageContaining("inside mixin package [test]");
            assertThatThrownBy(() -> transformer.addMixin(newMixin))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Registered target [" + registeredTarget + "]");
            assertThat(transformer.isMixinRegistered(newMixin)).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configurations);
        }
    }

    private static void writeMixin(Path root, String mixinClass, String target) throws IOException {
        String internalName = mixinClass.replace('.', '/');
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                internalName, null, "java/lang/Object", null);

        AnnotationVisitor mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        AnnotationVisitor targets = mixin.visitArray("targets");
        targets.visit(null, target);
        targets.visitEnd();
        mixin.visitEnd();
        writer.visitEnd();

        Path file = root.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, writer.toByteArray());
    }
}
