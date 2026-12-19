package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoadingTestProcesses;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Verifies strict propagation and lenient tolerance of mixin validation failures swallowed during posting.
 */
class StrictMixinValidationPropagationTest {

    /**
     * Verifies that a required invalid mixin fails strict loading and keeps its target blocked.
     *
     * @param directory temporary directory for the isolated process
     * @throws Exception if the probe process cannot start or fails
     */
    @Test
    void shouldPropagateSwallowedValidationFailureInStrictMode(@TempDir Path directory) throws Exception {
        LoadingTestProcesses.runJava(
                directory, StrictValidationProbe.class, List.of(), directory.toString(), "strict");
    }

    /**
     * Verifies that a lenient transformer loads the target and applies the valid mixin.
     *
     * @param directory temporary directory for the isolated process
     * @throws Exception if the probe process cannot start or fails
     */
    @Test
    void shouldKeepValidMixinWhenValidationFailureIsLenient(@TempDir Path directory) throws Exception {
        LoadingTestProcesses.runJava(
                directory, StrictValidationProbe.class, List.of(), directory.toString(), "lenient");
    }

    /**
     * Runs the synthetic mixin scenario in a fresh JVM because Mixin keeps process-wide configuration state.
     */
    public static final class StrictValidationProbe {
        private static final String ROOT = "avrix.strictfixture";
        private static final String TARGET = ROOT + ".targets.Target";
        private static final String SECOND_TARGET = ROOT + ".targets.SecondTarget";
        private static final String OTHER_TARGET = ROOT + ".targets.OtherTarget";
        private static final String INVALID_MIXIN = ROOT + ".invalid.InvalidMixin";
        private static final String SECOND_INVALID_MIXIN = ROOT + ".invalid2.SecondInvalidMixin";
        private static final String VALID_MIXIN = ROOT + ".valid.ValidMixin";

        private StrictValidationProbe() {
        }

        /**
         * Compiles synthetic fixtures, registers all mixins, and checks the selected strictness mode.
         *
         * @param args temporary directory followed by {@code strict} or {@code lenient}
         * @throws Exception if fixture compilation or assertions fail
         */
        public static void main(String[] args) throws Exception {
            Path classes = compile(Path.of(args[0]));
            boolean strict = "strict".equals(args[1]);
            try (KnotClassLoader loader = new KnotClassLoader(
                    new URL[]{classes.toUri().toURL()}, StrictValidationProbe.class.getClassLoader())) {
                MixinTransformer transformer = new MixinTransformer(loader, strict);
                loader.setClassTransformer(transformer);
                loader.setStrictTransformationFailures(strict);
                transformer.addMixin(INVALID_MIXIN);
                transformer.addMixin(SECOND_INVALID_MIXIN);
                transformer.addMixin(VALID_MIXIN);
                if (strict) {
                    assertStrictFailure(loader);
                } else {
                    assertLenientSuccess(loader);
                }
            }
        }

        private static void assertStrictFailure(KnotClassLoader loader) throws Exception {
            Throwable first = catchThrowable(() -> loader.loadClass(TARGET));
            assertThat(first).isInstanceOf(IllegalStateException.class);
            assertThat(first.getCause()).isInstanceOf(InvalidMixinException.class);
            InvalidMixinException cause = (InvalidMixinException) first.getCause();
            assertThat(cause.getMessage()).contains("was not found in the hierarchy");
            assertThat(cause.getMixin()).isNotNull();
            assertThat(cause.getMixin().getTargetClasses())
                    .anyMatch(target -> TARGET.equals(target.replace('/', '.')));
            assertThat(loader.isClassLoaded(TARGET)).isFalse();

            Throwable retry = catchThrowable(() -> loader.loadClass(TARGET));
            assertThat(retry).isInstanceOf(IllegalStateException.class);
            assertThat(retry.getCause()).isSameAs(cause);
            assertThat(loader.isClassLoaded(TARGET)).isFalse();

            Throwable second = catchThrowable(() -> loader.loadClass(SECOND_TARGET));
            assertThat(second).isInstanceOf(IllegalStateException.class);
            assertThat(second.getCause()).isInstanceOf(InvalidMixinException.class);
            InvalidMixinException secondCause = (InvalidMixinException) second.getCause();
            assertThat(secondCause).isNotSameAs(cause);
            assertThat(secondCause.getMixin().getTargetClasses())
                    .anyMatch(target -> SECOND_TARGET.equals(target.replace('/', '.')));
            assertThat(loader.isClassLoaded(SECOND_TARGET)).isFalse();

            Class<?> other = loader.loadClass(OTHER_TARGET);
            assertThat(other.getMethod("value").invoke(other.getDeclaredConstructor().newInstance()))
                    .isEqualTo("mixed");
        }

        private static void assertLenientSuccess(KnotClassLoader loader) throws Exception {
            Class<?> target = loader.loadClass(TARGET);
            assertThat(target.getMethod("value").invoke(target.getDeclaredConstructor().newInstance()))
                    .isEqualTo("mixed");
            Class<?> other = loader.loadClass(OTHER_TARGET);
            assertThat(other.getMethod("value").invoke(other.getDeclaredConstructor().newInstance()))
                    .isEqualTo("mixed");
        }

        private static Path compile(Path workspace) throws Exception {
            Path classes = Files.createDirectories(workspace.resolve("classes"));
            Map<String, String> sources = Map.of(
                    ".targets.Target", """
                            package $ROOT.targets;
                            /** Synthetic transform target. */
                            public class Target {
                                /**
                                 * Returns the original value.
                                 * @return original value
                                 */
                                public String value() { return "original"; }
                            }
                            """,
                    ".targets.SecondTarget", """
                            package $ROOT.targets;
                            /** Third synthetic transform target rejected by a second invalid mixin. */
                            public class SecondTarget {
                                /**
                                 * Returns the original value.
                                 * @return original value
                                 */
                                public String value() { return "original"; }
                            }
                            """,
                    ".targets.OtherTarget", """
                            package $ROOT.targets;
                            /** Second synthetic transform target. */
                            public class OtherTarget {
                                /**
                                 * Returns the original value.
                                 * @return original value
                                 */
                                public String value() { return "original"; }
                            }
                            """,
                    ".unrelated.Unrelated", """
                            package $ROOT.unrelated;
                            /** Synthetic superclass unrelated to the target hierarchy. */
                            public class Unrelated {
                            }
                            """,
                    ".invalid.InvalidMixin", """
                            package $ROOT.invalid;
                            import org.spongepowered.asm.mixin.Mixin;
                            /** Synthetic mixin whose superclass is absent from the target hierarchy. */
                            @Mixin(targets = "$ROOT.targets.Target")
                            public abstract class InvalidMixin extends $ROOT.unrelated.Unrelated {
                            }
                            """,
                    ".invalid2.SecondInvalidMixin", """
                            package $ROOT.invalid2;
                            import org.spongepowered.asm.mixin.Mixin;
                            /** Second invalid synthetic mixin targeting a separate target class. */
                            @Mixin(targets = "$ROOT.targets.SecondTarget")
                            public abstract class SecondInvalidMixin extends $ROOT.unrelated.Unrelated {
                            }
                            """,
                    ".valid.ValidMixin", """
                            package $ROOT.valid;
                            import org.spongepowered.asm.mixin.Mixin;
                            import org.spongepowered.asm.mixin.injection.At;
                            import org.spongepowered.asm.mixin.injection.Inject;
                            import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                            /** Synthetic valid mixin applied to the shared targets. */
                            @Mixin(targets = {"$ROOT.targets.Target", "$ROOT.targets.OtherTarget"})
                            public abstract class ValidMixin {
                                /**
                                 * Replaces the target value.
                                 * @param callback injection callback
                                 */
                                @Inject(method = "value", at = @At("HEAD"), cancellable = true, require = 1)
                                private void value(CallbackInfoReturnable<String> callback) {
                                    callback.setReturnValue("mixed");
                                }
                            }
                            """);
            List<Path> files = new ArrayList<>();
            for (Map.Entry<String, String> source : sources.entrySet()) {
                Path relative = Path.of((ROOT + source.getKey()).replace('.', '/') + ".java");
                Path file = workspace.resolve("src").resolve(relative);
                Files.createDirectories(file.getParent());
                Files.writeString(file, source.getValue().replace("$ROOT", ROOT));
                files.add(file);
            }
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertThat(compiler).isNotNull();
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            Path mixinLocation = Path.of(Mixin.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            String mixinPath = mixinLocation.toString();
            try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, null)) {
                boolean compiled = compiler.getTask(null, manager, diagnostics,
                        List.of("-proc:none", "-classpath", mixinPath, "-d", classes.toString()), null,
                        manager.getJavaFileObjectsFromPaths(files)).call();
                assertThat(compiled).as("Fixture compilation: %s", diagnostics.getDiagnostics()).isTrue();
            }
            return classes;
        }
    }
}
