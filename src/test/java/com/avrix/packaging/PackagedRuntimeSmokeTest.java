package com.avrix.packaging;

import com.avrix.api.GameProvider;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.ServiceManager;
import com.avrix.loader.LoaderFactory;
import com.avrix.plugins.PluginManager;
import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.ZomboidApprovalBatch;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import com.avrix.provider.zomboid.approval.ZomboidSwingApprovalMain;
import com.avrix.utils.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import test.loader.CaptureGameProvider;
import test.loader.TestGameProvider;
import test.plugin.CapturePlugin;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs isolated child JVMs against the distribution JAR, never the Gradle runtime classpath.
 */
public class PackagedRuntimeSmokeTest {

    private static final String TARGET_CLASS = "packaged.smoke.target.Target";
    private static final String MIXIN_CLASS = "packaged.smoke.mixin.Patch";

    @TempDir
    private Path directory;

    /**
     * Verifies the executable manifest and dependency wiring through the real bootstrap entrypoint.
     *
     * @throws Exception if the child JVM cannot be executed
     */
    @Test
    public void shouldRunExecutableJar() throws Exception {
        Result result = run(List.of("-D" + Constants.GAME_PROVIDER_PROPERTY + "=missing-smoke-provider",
                "-jar", loaderJar().toString()), "");
        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stderr()).contains("No GameProvider registered for ID [missing-smoke-provider]")
                .doesNotContain("NoClassDefFoundError", "ClassNotFoundException");
    }

    /**
     * Verifies service discovery, plugin parsing, a MixinExtras transformation, and packaged translations.
     *
     * @throws Exception if fixtures or the child JVM cannot be created
     */
    @Test
    public void shouldInitializeSelfContainedRuntime() throws Exception {
        Files.createFile(directory.resolve("ProjectZomboid64.exe"));
        Path plugins = Files.createDirectories(directory.resolve("plugins"));
        Path classes = compileMixinFixture();
        Path pluginJar = plugins.resolve("library.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            writeEntry(jar, "metadata.yml", ("schema: 1\nid: smoke-library\nname: Smoke Library\nversion: 1.0.0\n"
                    + "mixins:\n  - " + MIXIN_CLASS + "\n").getBytes(StandardCharsets.UTF_8));
            for (String name : List.of(TARGET_CLASS, MIXIN_CLASS)) {
                String resource = name.replace('.', '/') + ".class";
                writeEntry(jar, resource, Files.readAllBytes(classes.resolve(resource)));
            }
        }

        // Copy only the probe class, not test services, resources, JUnit, or dependency JARs.
        Path probeRoot = directory.resolve("probe");
        copyClass(probeRoot, RuntimeProbe.class);
        String classpath = loaderJar() + File.pathSeparator + probeRoot;
        Result result = run(List.of("-Dconsole.level=INFO",
                "-Davrix.game.dir=" + directory, "-Davrix.cachedir=" + directory.resolve("cache"),
                "-Davrix.approval.frontend=none", "-cp", classpath, RuntimeProbe.class.getName(),
                pluginJar.toString()), "");

        assertThat(result.exitCode()).withFailMessage(result.stdout() + result.stderr()).isZero();
        assertThat(result.stdout()).contains("PACKAGED_RUNTIME_OK");
    }

    /**
     * Verifies that Main redirects standard streams before plugin initialization.
     *
     * @throws Exception if fixtures or the child JVM cannot be created
     */
    @Test
    public void shouldCaptureInitializeOutputWhenRedirectIsEnabled() throws Exception {
        Path plugins = Files.createDirectories(directory.resolve("plugins"));
        Path redirectOutput = directory.resolve("redirect-output.log");
        Path pluginJar = plugins.resolve("capture-plugin.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            writeEntry(jar, "metadata.yml", ("schema: 1\nid: capture-plugin\nname: Capture Plugin\n"
                    + "version: 1.0.0\nentrypoint: " + CapturePlugin.class.getName() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            writeEntry(jar, CapturePlugin.class.getName().replace('.', '/') + ".class",
                    readClass(CapturePlugin.class));
        }

        Path probeRoot = directory.resolve("probe");
        copyClass(probeRoot, TestGameProvider.class);
        copyClass(probeRoot, CaptureGameProvider.class);
        Path services = directory.resolve("services");
        Path serviceFile = services.resolve("META-INF/services/" + GameProvider.class.getName());
        Files.createDirectories(serviceFile.getParent());
        Files.writeString(serviceFile, CaptureGameProvider.class.getName());

        String classpath = loaderJar() + File.pathSeparator + services + File.pathSeparator + probeRoot;
        Result result = run(List.of(
                "-Davrix.provider=" + CaptureGameProvider.ID,
                "-D" + CaptureGameProvider.REDIRECT_FILE_PROPERTY + "=" + redirectOutput,
                "-Davrix.approval.frontend=none",
                "-cp", classpath,
                "com.avrix.Main"
        ), "");

        assertThat(result.exitCode()).withFailMessage(result.stdout() + result.stderr()).isZero();
        assertThat(redirectOutput).exists();
        assertThat(Files.readString(redirectOutput)).contains(CapturePlugin.MARKER);
    }

    @ParameterizedTest
    @CsvSource({"client, true", "server, true", "client, false"})
    void shouldRespectRedirectionWhenGameBootstrapResetsStreams(String environment, boolean redirect) throws Exception {
        boolean server = environment.equals("server");
        String entrypoint = server ? "zombie.network.GameServer" : "zombie.gameStates.MainScreenState";
        Path classes = compileFixture(Map.of("zombie.Bootstrap", """
                package zombie;

                import java.io.FileDescriptor;
                import java.io.FileOutputStream;
                import java.io.PrintStream;
                import java.nio.charset.StandardCharsets;

                public class Bootstrap {
                    public static void bootstrap() {
                        if (started) {
                            return;
                        }
                        started = true;
                        var charset = StandardCharsets.UTF_8;
                        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, charset));
                        System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, charset));
                    }

                    public static boolean started;
                }
                """, entrypoint, """
                package %s;

                import java.io.PrintStream;
                import zombie.Bootstrap;

                public class %s {
                    public static void main(String[] args) {
                        boolean redirect = %b;
                        if (Bootstrap.started != redirect) {
                            throw new AssertionError("Unexpected bootstrap timing");
                        }
                        PrintStream out = System.out;
                        PrintStream err = System.err;
                        Bootstrap.bootstrap();
                        if (!Bootstrap.started || (out == System.out) != redirect || (err == System.err) != redirect) {
                            throw new AssertionError("Unexpected bootstrap stream ownership");
                        }
                        System.setOut(new PrintStream(System.out, true));
                        System.out.println("LOG  : General      f:0> ===== System specs =====");
                        System.err.println("ERROR: General      f:0> fixture error");
                    }
                }
                """.formatted(entrypoint.substring(0, entrypoint.lastIndexOf('.')),
                entrypoint.substring(entrypoint.lastIndexOf('.') + 1), redirect)));
        Path root = server ? Files.createDirectory(directory.resolve("java")) : directory;
        try (var jar = new JarOutputStream(Files.newOutputStream(root.resolve("projectzomboid.jar")))) {
            for (String name : List.of("zombie.Bootstrap", entrypoint)) {
                String resource = name.replace('.', '/') + ".class";
                writeEntry(jar, resource, Files.readAllBytes(classes.resolve(resource)));
            }
        }
        List<String> arguments = new ArrayList<>(List.of("-Davrix.game.dir=" + directory,
                "-Davrix.cachedir=" + directory.resolve("cache"), "-Davrix.environment=" + environment,
                "-jar", loaderJar().toString()));
        if (!redirect) {
            arguments.add("--no-redirect-log");
        }
        if (server) {
            arguments.add("--strict");
        }
        Result result = run(arguments, "");
        assertThat(result.exitCode()).withFailMessage(result.stdout() + result.stderr()).isZero();
        try (var logs = Files.list(directory.resolve("logs"))) {
            Path file = logs.filter(path -> path.toString().endsWith(".log")).findFirst().orElseThrow();
            String log = Files.readString(file);
            if (redirect) {
                String info = "INFO  > ===== System specs =====";
                String error = "ERROR > fixture error";
                assertThat(result.stdout()).containsOnlyOnce(info).doesNotContain("LOG  : General");
                assertThat(result.stderr()).containsOnlyOnce(error).doesNotContain("ERROR: General");
                assertThat(log).containsOnlyOnce(info).containsOnlyOnce(error);
            } else {
                assertThat(result.stdout()).contains("LOG  : General      f:0> ===== System specs =====");
                assertThat(result.stderr()).contains("ERROR: General      f:0> fixture error");
                assertThat(log).doesNotContain("System specs", "fixture error");
            }
        }
    }

    /**
     * Verifies the real approval subprocess entrypoint using only the shaded JAR in headless mode.
     *
     * @throws Exception if the protocol or child JVM cannot be used
     */
    @Test
    public void shouldRunPackagedApprovalProcess() throws Exception {
        StringWriter request = new StringWriter();
        var entry = new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve("plugin.jar"), "a".repeat(64), 0L, 0L, "", List.of());
        ZomboidApprovalBatch.writeRequest(request, List.of(entry));
        Result result = run(List.of("-Djava.awt.headless=true", "-cp", loaderJar().toString(),
                ZomboidSwingApprovalMain.class.getName()), request.toString());

        assertThat(result.exitCode()).withFailMessage(result.stderr()).isZero();
        var response = ZomboidApprovalBatch.readResponse(new StringReader(result.stdout()));
        assertThat(response.persist()).isFalse();
        assertThat(response.decisions()).isEmpty();
    }

    private Path loaderJar() {
        return Path.of(System.getProperty("avrix.test.loader.jar")).toAbsolutePath();
    }

    private Path compileMixinFixture() throws IOException {
        Map<String, String> sources = Map.of(TARGET_CLASS, """
                package packaged.smoke.target;

                /** Neutral target transformed by the packaged runtime, not by the test JVM. */
                public final class Target {
                    private Target() {
                    }

                    /**
                     * Returns the unmodified value before the fixture mixin is applied.
                     *
                     * @return original target value
                     */
                    public static String value() {
                        return "original";
                    }
                }
                """, MIXIN_CLASS, """
                package packaged.smoke.mixin;

                import com.llamalad7.mixinextras.injector.ModifyReturnValue;
                import org.spongepowered.asm.mixin.Mixin;
                import org.spongepowered.asm.mixin.injection.At;

                /** Appends a marker to packaged.smoke.target.Target.value through MixinExtras. */
                @Mixin(targets = "packaged.smoke.target.Target")
                public abstract class Patch {
                    @ModifyReturnValue(method = "value", at = @At("RETURN"), require = 1)
                    private static String appendMarker(String original) {
                        return original + ":packaged";
                    }
                }
                """);
        return compileFixture(sources);
    }

    private Path compileFixture(Map<String, String> sources) throws IOException {
        Path sourceRoot = Files.createDirectories(directory.resolve("sources"));
        Path classes = Files.createDirectories(directory.resolve("classes"));
        List<Path> files = new ArrayList<>();
        for (var entry : sources.entrySet()) {
            Path file = sourceRoot.resolve(entry.getKey().replace('.', File.separatorChar) + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue());
            files.add(file);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("The fixture compiler must be available on the test JDK").isNotNull();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            boolean compiled = compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none", "--release", "25", "-encoding", "UTF-8",
                            "-classpath", loaderJar().toString(), "-d", classes.toString()),
                    null, manager.getJavaFileObjectsFromPaths(files)).call();
            assertThat(compiled).as("Packaged fixture compilation: %s", diagnostics.getDiagnostics()).isTrue();
        }
        return classes;
    }

    private static byte[] readClass(Class<?> type) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        InputStream input = type.getResourceAsStream("/" + resource);
        assertThat(input).as("Missing class resource: %s", resource).isNotNull();
        try (input) {
            return input.readAllBytes();
        }
    }

    private static void copyClass(Path root, Class<?> type) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        Path target = root.resolve(resource);
        Files.createDirectories(target.getParent());
        Files.write(target, readClass(type));
    }

    private static void writeEntry(JarOutputStream jar, String name, byte[] bytes) throws IOException {
        jar.putNextEntry(new JarEntry(name));
        jar.write(bytes);
        jar.closeEntry();
    }

    private Result run(List<String> arguments, String input) throws Exception {
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")
                ? "java.exe" : "java";
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-Davrix.log.dir=" + directory.resolve("logs")));
        command.addAll(arguments);
        Path stdout = directory.resolve("stdout.txt");
        Path stderr = directory.resolve("stderr.txt");
        Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            try (var writer = process.getOutputStream()) {
                writer.write(input.getBytes(StandardCharsets.UTF_8));
            }
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("Packaged child JVM should terminate").isTrue();
            return new Result(process.exitValue(), Files.readString(stdout), Files.readString(stderr));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(5, TimeUnit.SECONDS))
                        .as("Packaged child JVM should terminate during cleanup").isTrue();
            }
        }
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }

    /**
     * Minimal child entrypoint that must run without any test or external dependency JARs.
     */
    public static final class RuntimeProbe {

        private static final Logger LOGGER = LoggerFactory.getLogger(RuntimeProbe.class);

        private RuntimeProbe() {
        }

        /**
         * Initializes the packaged runtime against a synthetic installation without launching game code.
         *
         * @param args path to the synthetic plugin archive containing the target and mixin
         * @throws IllegalStateException if the packaged version, translations, discovery, or mixin output is invalid
         * @throws Exception if the target cannot be loaded or invoked from its plugin archive
         */
        public static void main(String[] args) throws Exception {
            if (Constants.LOADER_VERSION.contains("%")) {
                throw new IllegalStateException("Unexpanded loader version");
            }
            var messages = new ApprovalMessages();
            if (messages.get(ApprovalMessage.WINDOW_TITLE).equals(ApprovalMessage.WINDOW_TITLE.key())) {
                throw new IllegalStateException("Missing approval translations");
            }
            try (var context = LoaderFactory.create(LoaderConfig.defaults())) {
                var loader = ServiceManager.get(KnotClassLoader.class);
                if (RuntimeProbe.class.getClassLoader().getResource(TARGET_CLASS.replace('.', '/') + ".class") != null
                        || loader.isClassLoaded(TARGET_CLASS)) {
                    throw new IllegalStateException("The neutral target was exposed before plugin initialization");
                }
                context.initialize();
                var plugins = ServiceManager.get(PluginManager.class);
                if (!plugins.getPlugins().containsKey("smoke-library")) {
                    throw new IllegalStateException("Packaged plugin discovery or parsing failed");
                }
                Class<?> target = Class.forName(TARGET_CLASS, true, loader);
                if (target.getClassLoader() != loader
                        || !Path.of(target.getProtectionDomain().getCodeSource().getLocation().toURI())
                        .equals(Path.of(args[0]))) {
                    throw new IllegalStateException("The target was not defined from the synthetic plugin archive");
                }
                if (!"original:packaged".equals(target.getMethod("value").invoke(null))) {
                    throw new IllegalStateException("The packaged MixinExtras injector did not transform the target");
                }
            }
            LOGGER.info("PACKAGED_RUNTIME_OK");
        }
    }
}
