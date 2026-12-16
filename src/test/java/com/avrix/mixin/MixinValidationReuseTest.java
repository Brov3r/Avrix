package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixins;
import test.game.TargetGameService;
import test.mixin.preflight.alpha.AlphaMixin;
import test.mixin.preflight.beta.BetaMixin;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that validated mixin declarations are reused only while their source bytes and package constraints stay
 * valid.
 */
class MixinValidationReuseTest {

    private static final String SWITCHED_MIXIN = "avrixverify.switchmixin.SwitchedMixin";
    private static final String SWITCHED_RESOURCE = SWITCHED_MIXIN.replace('.', '/') + ".class";
    private static final String NEST_MIXIN = "avrixverify.nestfixture.NestMixin";
    private static final String NEST_RESOURCE = NEST_MIXIN.replace('.', '/') + ".class";

    /**
     * Verifies that changed bytecode between validation and registration is parsed again and validated.
     *
     * @param tempDir temporary directory holding both class sources
     * @throws Exception if the fixture class files cannot be written
     */
    @Test
    void shouldReparseWhenSourceChangesBetweenValidationAndRegistration(@TempDir Path tempDir) throws Exception {
        URL firstSource = writeClassResource(
                tempDir.resolve("first"), mixinClassBytes("avrixverify.switchtarget.ValidTarget"));
        URL secondSource = writeClassResource(
                tempDir.resolve("second"), mixinClassBytes("avrixverify.switchmixin.InsideTarget"));
        try (SwitchableSourceClassLoader loader = new SwitchableSourceClassLoader(
                new URL[0], getClass().getClassLoader(), SWITCHED_RESOURCE)) {
            MixinTransformer transformer = new MixinTransformer(loader);
            loader.use(firstSource);
            int configsBefore = Mixins.getConfigs().size();

            transformer.validateMixins(List.of(SWITCHED_MIXIN));

            loader.use(secondSource);
            // Force the bytecode provider to re-resolve the source instead of using its classpath-version fast path.
            loader.addURL(Files.createDirectories(tempDir.resolve("unrelated")).toUri().toURL(), false);

            assertThatThrownBy(() -> transformer.addMixin(SWITCHED_MIXIN, "source.change.plugin"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must not share its package");
            assertThat(transformer.isMixinRegistered(SWITCHED_MIXIN)).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configsBefore);
        }
    }

    /**
     * Verifies that package compatibility is checked again when another mixin package was registered after validation.
     *
     * @throws Exception if the test class loader cannot be closed
     */
    @Test
    void shouldRevalidateCompatibilityWhenRegisteredPackagesChange() throws Exception {
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            String alpha = AlphaMixin.class.getName();
            String beta = BetaMixin.class.getName();
            int configsBefore = Mixins.getConfigs().size();

            transformer.validateMixins(List.of(beta));
            transformer.addMixin(alpha);
            int configsAfterAlpha = Mixins.getConfigs().size();
            assertThat(configsAfterAlpha).isEqualTo(configsBefore + 1);

            assertThatThrownBy(() -> transformer.addMixin(beta, "validation.reuse.plugin"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("already registered");
            assertThat(transformer.isMixinRegistered(beta)).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configsAfterAlpha);
        }
    }

    /**
     * Verifies that a target lookup failure leaves no configuration or registration state and allows a retry.
     *
     * @param tempDir temporary directory holding the mixin class source
     * @throws Exception if the fixture class file cannot be written
     */
    @Test
    void shouldLeaveNoStateWhenTargetLookupFailsBeforeRegistration(@TempDir Path tempDir) throws Exception {
        URL mixinSource = writeClassResource(
                tempDir.resolve("nest"), NEST_RESOURCE,
                innerClassMixinBytes(NEST_MIXIN, TargetGameService.class.getName()));
        String targetResource = TargetGameService.class.getName().replace('.', '/') + ".class";
        try (FailingTargetClassLoader loader = new FailingTargetClassLoader(
                new URL[0], getClass().getClassLoader(), NEST_RESOURCE, mixinSource, targetResource)) {
            MixinTransformer transformer = new MixinTransformer(loader);
            int configsBefore = Mixins.getConfigs().size();

            loader.failWith(new AssertionError("target lookup failure"));
            assertThatThrownBy(() -> transformer.addMixin(NEST_MIXIN))
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("target lookup failure");
            assertThat(transformer.isMixinRegistered(NEST_MIXIN)).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configsBefore);

            loader.failWith(new SecurityException("target integrity failure"));
            assertThatThrownBy(() -> transformer.addMixin(NEST_MIXIN))
                    .isInstanceOf(SecurityException.class)
                    .hasMessage("target integrity failure");
            assertThat(transformer.isMixinRegistered(NEST_MIXIN)).isFalse();
            assertThat(Mixins.getConfigs()).hasSize(configsBefore);

            loader.failWith(null);
            transformer.addMixin(NEST_MIXIN);
            assertThat(transformer.isMixinRegistered(NEST_MIXIN)).isTrue();
            assertThat(Mixins.getConfigs()).hasSize(configsBefore + 1);
        }
    }

    private static byte[] mixinClassBytes(String target) {
        return mixinClassBytes(SWITCHED_MIXIN, target, false);
    }

    private static byte[] innerClassMixinBytes(String className, String target) {
        return mixinClassBytes(className, target, true);
    }

    private static byte[] mixinClassBytes(String className, String target, boolean ownInnerClass) {
        String internalName = className.replace('.', '/');
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                internalName, null, "java/lang/Object", null);
        AnnotationVisitor mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        AnnotationVisitor targets = mixin.visitArray("targets");
        targets.visit(null, target);
        targets.visitEnd();
        mixin.visitEnd();
        if (ownInnerClass) {
            writer.visitInnerClass(internalName + "$Inner", internalName, "Inner", Opcodes.ACC_STATIC);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static URL writeClassResource(Path root, byte[] bytes) throws IOException {
        return writeClassResource(root, SWITCHED_RESOURCE, bytes);
    }

    private static URL writeClassResource(Path root, String resourcePath, byte[] bytes) throws IOException {
        Path file = root.resolve(resourcePath);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        return file.toUri().toURL();
    }

    private static final class FailingTargetClassLoader extends KnotClassLoader {
        private final String mixinResourcePath;
        private final URL mixinResource;
        private final String targetResourcePath;
        private Throwable failure;

        private FailingTargetClassLoader(
                URL[] urls,
                ClassLoader parent,
                String mixinResourcePath,
                URL mixinResource,
                String targetResourcePath) {
            super(urls, parent);
            this.mixinResourcePath = mixinResourcePath;
            this.mixinResource = mixinResource;
            this.targetResourcePath = targetResourcePath;
        }

        private void failWith(Throwable failure) {
            this.failure = failure;
        }

        /**
         * Serves the fixture mixin resource and injects the configured target lookup failure.
         *
         * @param name requested resource path
         * @return configured fixture mixin URL or the ordinary local lookup result
         */
        @Override
        public URL findResource(String name) {
            if (targetResourcePath.equals(name)) {
                if (failure instanceof Error error) {
                    throw error;
                }
                if (failure instanceof RuntimeException exception) {
                    throw exception;
                }
            }
            if (mixinResourcePath.equals(name)) {
                return mixinResource;
            }
            return super.findResource(name);
        }
    }

    private static final class SwitchableSourceClassLoader extends KnotClassLoader {
        private final String resourcePath;
        private URL resource;

        private SwitchableSourceClassLoader(URL[] urls, ClassLoader parent, String resourcePath) {
            super(urls, parent);
            this.resourcePath = resourcePath;
        }

        private void use(URL resource) {
            this.resource = resource;
        }

        /**
         * Serves the watched class resource from the currently selected source.
         *
         * @param name requested resource path
         * @return configured fixture URL for the watched resource, or the ordinary local lookup result
         */
        @Override
        public URL findResource(String name) {
            if (resourcePath.equals(name)) {
                return resource;
            }
            return super.findResource(name);
        }
    }
}
