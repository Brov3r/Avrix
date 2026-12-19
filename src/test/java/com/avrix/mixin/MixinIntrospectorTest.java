package com.avrix.mixin;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies mixin target scanning without loading mixin classes.
 */
class MixinIntrospectorTest {

    @Test
    void shouldDeduplicateAndNormalizeTargetsInDeclarationOrder() {
        MixinIntrospector.Result result = MixinIntrospector.scan(mixinClassBytes(
                new String[]{"alpha.First", "beta.Second"},
                new String[]{"alpha/First", "alpha.First", "   ", "gamma.Third", "beta.Second"}
        ));

        assertThat(result.mixin()).isTrue();
        assertThat(result.targetClasses()).containsExactly("alpha.First", "beta.Second", "gamma.Third");
    }

    @Test
    void shouldPreserveSingleTarget() {
        MixinIntrospector.Result result = MixinIntrospector.scan(
                mixinClassBytes(null, new String[]{"only.Target"}));

        assertThat(result.mixin()).isTrue();
        assertThat(result.targetClasses()).containsExactly("only.Target");
    }

    private static byte[] mixinClassBytes(String[] classValues, String[] targetNames) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                "avrixverify/introspector/FixtureMixin", null, "java/lang/Object", null);

        AnnotationVisitor mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        if (classValues != null) {
            AnnotationVisitor values = mixin.visitArray("value");
            for (String classValue : classValues) {
                values.visit(null, Type.getObjectType(classValue.replace('.', '/')));
            }
            values.visitEnd();
        }
        if (targetNames != null) {
            AnnotationVisitor targets = mixin.visitArray("targets");
            for (String targetName : targetNames) {
                targets.visit(null, targetName);
            }
            targets.visitEnd();
        }
        mixin.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
