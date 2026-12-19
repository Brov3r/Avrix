package com.avrix.mixin;

import com.avrix.core.ClassTransformer;
import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises synthetic class generation and static accessor postprocessing through the real Mixin runtime.
 */
class MixinGeneratedClassesTest {

    @TempDir
    private Path directory;

    @Test
    void shouldGenerateModifyArgsClassesWithoutDuplicatingParentRuntime() throws Exception {
        String root = "loading.generated.arguments";
        Path classes = compile(root, Map.of(
                ".target.Target", """
                        package $ROOT.target;
                        /** Target whose invocation arguments are changed. */
                        public class Target {
                            /**
                             * Invokes the original method.
                             * @return original invocation result
                             */
                            public static String call() { return join("old", 1); }
                            /**
                             * Combines the supplied arguments.
                             * @param text text argument
                             * @param number numeric argument
                             * @return combined arguments
                             */
                            public static String join(String text, int number) { return text + ":" + number; }
                        }
                        """,
                ".mixins.Patch", """
                        package $ROOT.mixins;
                        import org.spongepowered.asm.mixin.Mixin;
                        import org.spongepowered.asm.mixin.injection.At;
                        import org.spongepowered.asm.mixin.injection.ModifyArgs;
                        import org.spongepowered.asm.mixin.injection.invoke.arg.Args;
                        /** Changes arguments passed by the neutral Target class. */
                        @Mixin(targets = "$ROOT.target.Target")
                        public class Patch {
                            @ModifyArgs(method = "call", at = @At(value = "INVOKE",
                                target = "L$INTERNAL/target/Target;join(Ljava/lang/String;I)Ljava/lang/String;"))
                            private static void arguments(Args args) { args.set(0, "new"); }
                        }
                        """));
        try (KnotClassLoader loader = loader(classes)) {
            MixinTransformer mixins = new MixinTransformer(loader, true);
            RecordingTransformer recorder = new RecordingTransformer(mixins);
            loader.setClassTransformer(recorder);
            assertThat(mixins.generateClass("loading.unknown.BeforeSelection")).isNull();
            mixins.addMixin(root + ".mixins.Patch");
            Class<?> target = loader.loadClass(root + ".target.Target");

            assertThat(target.getMethod("call").invoke(null)).isEqualTo("new:1");
            assertThat(loader.loadClass(Args.class.getName())).isSameAs(Args.class);
            assertGeneratedClasses(loader, recorder.generated, "org.spongepowered.asm.synthetic.args.Args$");
            assertThat(mixins.generateClass("loading.unknown.AfterSelection")).isNull();
            assertThatThrownBy(() -> loader.loadClass("loading.unknown.Absent"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void shouldGenerateAnonymousClassesUsedByAnInjection() throws Exception {
        String root = "loading.generated.anonymous";
        Path classes = compile(root, Map.of(
                ".target.Target", """
                        package $ROOT.target;
                        /** Target with a replaceable value. */
                        public class Target {
                            /**
                             * Returns the original value.
                             * @return original value
                             */
                            public static String value() { return "original"; }
                        }
                        """,
                ".mixins.Patch", """
                        package $ROOT.mixins;
                        import java.util.function.Supplier;
                        import org.spongepowered.asm.mixin.Mixin;
                        import org.spongepowered.asm.mixin.injection.At;
                        import org.spongepowered.asm.mixin.injection.Inject;
                        import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                        /** Supplies Target.value through a remapped anonymous class. */
                        @Mixin(targets = "$ROOT.target.Target")
                        public class Patch {
                            @Inject(method = "value", at = @At("HEAD"), cancellable = true)
                            private static void value(CallbackInfoReturnable<String> ci) {
                                ci.setReturnValue(new Supplier<String>() {
                                    /**
                                     * Supplies the replacement value.
                                     * @return replacement value
                                     */
                                    public String get() { return "anonymous"; }
                                }.get());
                            }
                        }
                        """));
        try (KnotClassLoader loader = loader(classes)) {
            MixinTransformer mixins = new MixinTransformer(loader, true);
            RecordingTransformer recorder = new RecordingTransformer(mixins);
            loader.setClassTransformer(recorder);
            mixins.addMixin(root + ".mixins.Patch");
            Class<?> target = loader.loadClass(root + ".target.Target");

            assertThat(target.getMethod("value").invoke(null)).isEqualTo("anonymous");
            assertGeneratedClasses(loader, recorder.generated, root + ".target.Target$");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPreserveNestAccessForAnonymousClassesInNestedTargets(boolean outerFirst) throws Exception {
        String root = "loading.generated.nested" + (outerFirst ? "outerfirst" : "innerfirst");
        Path classes = compile(root, Map.of(
                ".target.Outer", """
                        package $ROOT.target;
                        /** Outer class containing the target class. */
                        public class Outer {
                            /** Target nested class with a replaceable value. */
                            public static class Inner {
                                /**
                                 * Returns the original value.
                                 * @return original value
                                 */
                                public static String value() { return "original"; }
                            }
                        }
                        """,
                ".mixins.Patch", """
                        package $ROOT.mixins;
                        import java.util.function.Supplier;
                        import org.spongepowered.asm.mixin.Mixin;
                        import org.spongepowered.asm.mixin.injection.At;
                        import org.spongepowered.asm.mixin.injection.Inject;
                        import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                        /** Supplies Target.Inner.value through a private helper called by an anonymous class. */
                        @Mixin(targets = "$ROOT.target.Outer$Inner")
                        public class Patch {
                            /**
                             * Replaces the target value.
                             * @param ci callback
                             */
                            @Inject(method = "value", at = @At("HEAD"), cancellable = true)
                            private static void value(CallbackInfoReturnable<String> ci) {
                                ci.setReturnValue(new Supplier<String>() {
                                    /**
                                     * Supplies the replacement value.
                                     * @return replacement value
                                     */
                                    public String get() { return helper(); }
                                }.get());
                            }
                            /**
                             * Private helper moved into the target by Mixin.
                             * @return replacement value
                             */
                            private static String helper() { return "patched"; }
                        }
                        """));
        try (KnotClassLoader loader = loader(classes)) {
            MixinTransformer mixins = new MixinTransformer(loader, true);
            RecordingTransformer recorder = new RecordingTransformer(mixins);
            loader.setClassTransformer(recorder);
            mixins.addMixin(root + ".mixins.Patch");
            assertThat(loader.isClassLoaded(root + ".target.Outer")).isFalse();
            assertThat(loader.isClassLoaded(root + ".target.Outer$Inner")).isFalse();
            if (outerFirst) {
                Class.forName(root + ".target.Outer", false, loader);
                assertThat(loader.isClassLoaded(root + ".target.Outer")).isTrue();
            }
            Class<?> inner = loader.loadClass(root + ".target.Outer$Inner");
            Class<?> outer = loader.loadClass(root + ".target.Outer");

            assertThat(inner.getMethod("value").invoke(null)).isEqualTo("patched");
            assertThat(inner.getDeclaredMethod("helper")).isNotNull();
            assertGeneratedClasses(loader, recorder.generated, root + ".target.Outer$Inner$");
            Class<?> generated = loader.loadClass(recorder.generated.iterator().next());
            assertThat(generated.getNestHost()).isSameAs(outer);
            assertThat(generated.getNestMembers()).contains(outer, inner, generated);
            assertThat(outer.getNestMembers()).contains(generated);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPostprocessStaticAccessorAndInvokerInEitherLoadOrder(boolean accessorFirst) throws Exception {
        String root = "loading.generated." + (accessorFirst ? "accessorfirst" : "targetfirst");
        Path classes = compile(root, Map.of(
                ".target.Target", """
                        package $ROOT.target;
                        /** Target with private static members exposed by a mixin interface. */
                        public class Target {
                            private static int number = 11;
                            private static int secret(int increment) { return number + increment; }
                        }
                        """,
                ".mixins.Access", """
                        package $ROOT.mixins;
                        import org.spongepowered.asm.mixin.Mixin;
                        import org.spongepowered.asm.mixin.gen.Accessor;
                        import org.spongepowered.asm.mixin.gen.Invoker;
                        /** Exposes the neutral Target class's private static members. */
                        @Mixin(targets = "$ROOT.target.Target")
                        public interface Access {
                            /**
                             * Reads the target field.
                             * @return target field value
                             * @throws AssertionError if the accessor has not been postprocessed
                             */
                            @Accessor("number")
                            static int getNumber() {
                                Runnable unused = () -> {};
                                throw new AssertionError("accessor stub");
                            }
                            /**
                             * Changes the target field.
                             * @param value replacement field value
                             * @throws AssertionError if the setter has not been postprocessed
                             */
                            @Accessor("number")
                            static void setNumber(int value) { throw new AssertionError("setter stub"); }
                            /**
                             * Invokes the private target method.
                             * @param increment amount added to the field
                             * @return target result
                             * @throws AssertionError if the invoker has not been postprocessed
                             */
                            @Invoker("secret")
                            static int invokeSecret(int increment) { throw new AssertionError("invoker stub"); }
                        }
                        """,
                ".mixins.Patch", """
                        package $ROOT.mixins;
                        import org.spongepowered.asm.mixin.Mixin;
                        import org.spongepowered.asm.mixin.injection.At;
                        import org.spongepowered.asm.mixin.injection.Inject;
                        import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                        /** Adjusts the private Target.secret method reached through an invoker. */
                        @Mixin(targets = "$ROOT.target.Target")
                        public class Patch {
                            @Inject(method = "secret", at = @At("RETURN"), cancellable = true)
                            private static void secret(int increment, CallbackInfoReturnable<Integer> ci) {
                                ci.setReturnValue(ci.getReturnValue() + 100);
                            }
                        }
                        """));
        try (KnotClassLoader loader = loader(classes)) {
            MixinTransformer mixins = new MixinTransformer(loader, true);
            loader.setClassTransformer(mixins);
            byte[] unregistered = Files.readAllBytes(classes.resolve(
                    (root + ".mixins.Access").replace('.', '/') + ".class"));
            assertThat(mixins.transform(root + ".mixins.Access", unregistered)).isNull();
            mixins.addMixins(List.of(root + ".mixins.Access", root + ".mixins.Patch"));
            assertThat(loader.isClassLoaded(root + ".target.Target")).isFalse();
            if (!accessorFirst) {
                Class.forName(root + ".target.Target", false, loader);
            }
            Class<?> access = Class.forName(root + ".mixins.Access", false, loader);
            if (accessorFirst) {
                assertThat(loader.isClassLoaded(root + ".target.Target")).isFalse();
            }

            assertThat(access.getMethod("invokeSecret", int.class).invoke(null, 2)).isEqualTo(113);
            assertThat(access.getMethod("getNumber").invoke(null)).isEqualTo(11);
            access.getMethod("setNumber", int.class).invoke(null, 20);
            assertThat(access.getMethod("invokeSecret", int.class).invoke(null, 2)).isEqualTo(122);
        }
    }

    private KnotClassLoader loader(Path classes) throws Exception {
        KnotClassLoader loader = new KnotClassLoader(
                new URL[]{classes.toUri().toURL()}, getClass().getClassLoader());
        loader.setStrictTransformationFailures(true);
        return loader;
    }

    private static void assertGeneratedClasses(KnotClassLoader loader, Set<String> names, String prefix)
            throws Exception {
        assertThat(names).isNotEmpty().allMatch(name -> name.startsWith(prefix));
        for (String name : names) {
            Class<?> generated = loader.loadClass(name);
            assertThat(generated.getClassLoader()).isSameAs(loader);
            assertThat(loader.loadClass(name)).isSameAs(generated);
            assertThat(new CompositeClassProvider(loader).getClassNode(name).name)
                    .isEqualTo(name.replace('.', '/'));
        }
    }

    private Path compile(String root, Map<String, String> sources) throws Exception {
        Path classes = Files.createDirectories(directory.resolve("classes"));
        List<Path> files = new ArrayList<>();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = directory.resolve("src").resolve((root + source.getKey()).replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue()
                    .replace("$INTERNAL", root.replace('.', '/'))
                    .replace("$ROOT", root));
            files.add(file);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        String mixinPath = Path.of(Mixin.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            boolean compiled = compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none", "-classpath", mixinPath, "-d", classes.toString()), null,
                    manager.getJavaFileObjectsFromPaths(files)).call();
            assertThat(compiled).as("Fixture compilation: %s", diagnostics.getDiagnostics()).isTrue();
        }
        return classes;
    }

    private static final class RecordingTransformer implements ClassTransformer {
        private final MixinTransformer mixins;
        private final Set<String> generated = new LinkedHashSet<>();

        private RecordingTransformer(MixinTransformer mixins) {
            this.mixins = mixins;
        }

        /**
         * Applies the real Mixin transformation.
         *
         * @param className binary name of the requested class
         * @param originalBytes unmodified class bytes
         * @return transformed bytes, or {@code null} if unchanged
         */
        @Override
        public byte[] transform(String className, byte[] originalBytes) {
            return mixins.transform(className, originalBytes);
        }

        /**
         * Records successful generation without changing registry lookup.
         *
         * @param className binary name requested by the classloader
         * @return generated bytes, or {@code null} for unknown names
         * @throws IllegalStateException if a registered class cannot be generated
         */
        @Override
        public byte[] generateClass(String className) {
            byte[] bytes = mixins.generateClass(className);
            if (bytes != null) {
                generated.add(className);
            }
            return bytes;
        }
    }
}
