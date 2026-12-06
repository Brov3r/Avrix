package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mixins;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that every generated mixin adds exactly one Mixin configuration.
 */
class MixinRegistrationConfigGrowthTest {
    private static final int MIXIN_COUNT = 12;
    private static final String TARGET_CLASS = "avrixverify.gen.target.GeneratedTarget";
    private static final String MIXIN_PACKAGE = "avrixverify.gen.mixins";

    /**
     * Compiles generated mixins, registers them one by one, and verifies linear configuration growth.
     *
     * @param tempDir temporary directory for generated sources and classes
     * @throws Exception if compilation or registration fails
     */
    @Test
    void shouldAddOneConfigurationPerGeneratedMixin(@TempDir Path tempDir) throws Exception {
        Path sourceDir = tempDir.resolve("src");
        Path classesDir = tempDir.resolve("classes");
        Path targetSource = sourceDir.resolve(TARGET_CLASS.replace('.', '/') + ".java");
        Files.createDirectories(targetSource.getParent());
        Files.createDirectories(classesDir);
        Files.writeString(targetSource, targetSource(), StandardCharsets.UTF_8);

        List<Path> sources = new ArrayList<>();
        sources.add(targetSource);
        for (int i = 0; i < MIXIN_COUNT; i++) {
            Path mixinSource = sourceDir.resolve(MIXIN_PACKAGE.replace('.', '/') + "/GeneratedMixin" + i + ".java");
            Files.createDirectories(mixinSource.getParent());
            Files.writeString(mixinSource, mixinSource(i), StandardCharsets.UTF_8);
            sources.add(mixinSource);
        }

        compile(sources, classesDir);

        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{classesDir.toUri().toURL()}, getClass().getClassLoader())) {
            MixinTransformer transformer = new MixinTransformer(loader);
            int configsBefore = Mixins.getConfigs().size();

            for (int i = 0; i < MIXIN_COUNT; i++) {
                transformer.addMixin(MIXIN_PACKAGE + ".GeneratedMixin" + i);
            }

            assertThat(Mixins.getConfigs()).hasSize(configsBefore + MIXIN_COUNT);

            transformer.addMixin(MIXIN_PACKAGE + ".GeneratedMixin0");
            assertThat(Mixins.getConfigs()).hasSize(configsBefore + MIXIN_COUNT);
        }
    }

    private static void compile(List<Path> sources, Path classesDir) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();

        String mixinClasspath = Path.of(
                Mixin.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        ).toString();

        List<String> arguments = new ArrayList<>();
        arguments.add("-classpath");
        arguments.add(mixinClasspath);
        arguments.add("-d");
        arguments.add(classesDir.toString());
        for (Path source : sources) {
            arguments.add(source.toString());
        }

        int result = compiler.run(null, null, null, arguments.toArray(String[]::new));
        assertThat(result).isZero();
    }

    private static String targetSource() {
        return """
                package avrixverify.gen.target;

                /**
                 * Target for generated registration mixins.
                 */
                public class GeneratedTarget {

                    /**
                     * Returns a constant payload.
                     *
                     * @return payload
                     */
                    public String payload() {
                        return "target";
                    }
                }
                """;
    }

    private static String mixinSource(int index) {
        return """
                package avrixverify.gen.mixins;

                import org.spongepowered.asm.mixin.Mixin;
                import avrixverify.gen.target.GeneratedTarget;

                /**
                 * Generated registration-only mixin.
                 */
                @Mixin(GeneratedTarget.class)
                public abstract class GeneratedMixin%d {
                }
                """.formatted(index);
    }
}
