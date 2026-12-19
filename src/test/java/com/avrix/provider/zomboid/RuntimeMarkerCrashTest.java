package com.avrix.provider.zomboid;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the runtime marker is removed when the loader process is killed.
 */
@EnabledOnOs(OS.WINDOWS)
public class RuntimeMarkerCrashTest {

    @TempDir
    private Path directory;

    /**
     * Verifies that a forcibly terminated loader process does not leave the runtime marker behind.
     *
     * @throws Exception if the child process cannot be started or stopped
     */
    @Test
    public void shouldRemoveMarkerAfterForcedTermination() throws Exception {
        Path game = Files.createDirectories(directory.resolve("game"));
        Path cache = Files.createDirectories(directory.resolve("cache"));
        Path marker = cache.resolve("Lua").resolve(ZomboidConstants.RUNTIME_MARKER_NAME);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java.exe");

        ProcessBuilder builder = new ProcessBuilder(
                java.toString(),
                "-cp", System.getProperty("java.class.path"),
                Holder.class.getName(),
                game.toString(),
                cache.toString()
        ).redirectError(directory.resolve("stderr.log").toFile());
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        Process process = builder.start();
        var reader = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("marker-crash-output").factory());
        try {
            BufferedReader output = process.inputReader(StandardCharsets.UTF_8);
            var ready = reader.submit(output::readLine);
            assertThat(ready.get(20, TimeUnit.SECONDS)).isEqualTo("READY");
            assertThat(marker).isRegularFile();
            assertThat(process.isAlive()).isTrue();
        } finally {
            try {
                process.destroyForcibly();
                assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            } finally {
                reader.shutdownNow();
                assertThat(reader.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                process.getOutputStream().close();
                process.getInputStream().close();
                process.getErrorStream().close();
            }
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Files.exists(marker) && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertThat(marker).doesNotExist();
    }

    /**
     * Child process entrypoint that holds the runtime marker open until it is killed.
     */
    public static final class Holder {

        /**
         * Prevents instantiation of the child process helper.
         *
         * @throws UnsupportedOperationException always
         */
        private Holder() {
            throw new UnsupportedOperationException("This is a helper class and cannot be instantiated.");
        }

        /**
         * Creates the runtime marker and waits until the parent terminates the process.
         *
         * @param args game directory followed by the cache directory
         * @throws Exception if the marker cannot be created
         * @throws IllegalStateException if marker activation fails
         */
        public static void main(String[] args) throws Exception {
            System.setProperty("user.dir", args[0]);
            try (var marker = new ZomboidRuntimeMarker()) {
                if (marker.activate(Path.of(args[1])).isEmpty()) {
                    throw new IllegalStateException("Marker activation failed");
                }
                System.out.println("READY");
                System.out.flush();
                new CountDownLatch(1).await();
            }
        }
    }
}
