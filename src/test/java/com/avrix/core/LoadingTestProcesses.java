package com.avrix.core;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs isolated loading probes with bounded process waits and diagnostics stored in a test-owned directory.
 */
public final class LoadingTestProcesses {
    private LoadingTestProcesses() {
    }

    /**
     * Runs a Java probe with the complete test runtime classpath.
     *
     * @param directory temporary directory owned by the calling test
     * @param entrypoint class containing the probe's main method
     * @param vmArguments JVM options applied before the probe is initialized
     * @param arguments probe arguments
     * @return merged standard output and error
     * @throws Exception if the process cannot start or finish successfully
     */
    public static String runJava(
            Path directory, Class<?> entrypoint, List<String> vmArguments, String... arguments) throws Exception {
        String suffix = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? ".exe" : "";
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java" + suffix).toString());
        command.addAll(vmArguments);
        command.add("-cp");
        command.add(classpath(entrypoint.getClassLoader()));
        command.add(entrypoint.getName());
        command.addAll(List.of(arguments));
        return run(command, directory);
    }

    static String runTool(Path executable, List<String> arguments, Path directory)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(arguments);
        return run(command, directory);
    }

    private static String run(List<String> command, Path directory) throws IOException, InterruptedException {
        Path log = Files.createTempFile(directory, "loading-process-", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            boolean finished = process.waitFor(60, TimeUnit.SECONDS);
            assertThat(finished).as("Process timed out: %s%n%s", command, Files.readString(log)).isTrue();
            String output = Files.readString(log, StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("Process failed: %s%n%s", command, output).isZero();
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("Process did not terminate: %s", command).isTrue();
        }
    }

    private static String classpath(ClassLoader loader) throws Exception {
        Set<String> entries = new LinkedHashSet<>();
        for (ClassLoader current = loader; current != null; current = current.getParent()) {
            if (current instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    if ("file".equalsIgnoreCase(url.getProtocol())) {
                        entries.add(Path.of(url.toURI()).toString());
                    }
                }
            }
        }
        for (String entry : System.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator))) {
            if (!entry.isBlank()) {
                entries.add(entry);
            }
        }
        return String.join(File.pathSeparator, entries);
    }
}
