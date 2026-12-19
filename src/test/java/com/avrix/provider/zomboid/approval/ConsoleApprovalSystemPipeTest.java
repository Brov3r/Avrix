package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises production System.in using real child-process pipes, never a simulated available() EOF.
 */
@Timeout(25)
@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class ConsoleApprovalSystemPipeTest {
    @TempDir
    private Path directory;

    @Test
    void shouldFinishOnClosedPipeWithoutWaitingForTimeout() throws Exception {
        Process child = start("eof");
        try {
            child.getOutputStream().close();
            awaitExit(child);
            Properties result = result();

            assertThat(result.getProperty("count")).isEqualTo("0");
            assertThat(Long.parseLong(result.getProperty("millis"))).isLessThan(2000L);
            assertThat(result.getProperty("same")).isEqualTo("true");
        } finally {
            stop(child);
        }
    }

    @Test
    void shouldKeepFinalAnswerWithoutLfOnClosedPipe() throws Exception {
        Process child = start("eof");
        try {
            try (var input = child.getOutputStream()) {
                input.write("y\ny".getBytes(StandardCharsets.UTF_8));
            }
            awaitExit(child);
            Properties result = result();

            assertThat(result.getProperty("count")).isEqualTo("1");
            assertThat(result.getProperty("allow")).isEqualTo("true");
            assertThat(result.getProperty("persist")).isEqualTo("true");
            assertThat(Long.parseLong(result.getProperty("millis"))).isLessThan(2000L);
        } finally {
            stop(child);
        }
    }

    @Test
    void shouldPreserveTheFirstServerCommandsAfterTimeout() throws Exception {
        Process child = start("timeout");
        try {
            awaitFile(child, "ready");
            assertThat(Files.readString(directory.resolve("available.txt"))).isEqualTo("0");
            assertThat(result().getProperty("count")).isEqualTo("0");
            try (var input = child.getOutputStream()) {
                input.write("status\nsave\n".getBytes(StandardCharsets.UTF_8));
            }
            awaitExit(child);

            assertThat(Files.readString(directory.resolve("commands.txt"))).isEqualTo("status\nsave");
            assertThat(Files.readString(directory.resolve("restored.txt"))).isEqualTo("true");
        } finally {
            stop(child);
        }
    }

    @Test
    void shouldNotReadAheadOrReplaceStdinAfterSynchronousCrLfAnswers() throws Exception {
        Process child = start("synchronous");
        try {
            try (var input = child.getOutputStream()) {
                input.write("n\ny\r\nstatus\nsave\n".getBytes(StandardCharsets.UTF_8));
            }
            awaitExit(child);

            assertThat(result().getProperty("same")).isEqualTo("true");
            assertThat(result().getProperty("persist")).isEqualTo("true");
            assertThat(Files.readString(directory.resolve("commands.txt"))).isEqualTo("status\nsave");
        } finally {
            stop(child);
        }
    }

    private Process start(String mode) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        return new ProcessBuilder(java.toString(), "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-Djava.awt.headless=true", "-cp", ApprovalProcessTestSupport.childClasspath(),
                PipeChild.class.getName(), mode, directory.toString())
                .directory(directory.toFile())
                .redirectOutput(directory.resolve("stdout.txt").toFile())
                .redirectError(directory.resolve("stderr.txt").toFile())
                .start();
    }

    private void awaitExit(Process child) throws Exception {
        assertThat(child.waitFor(10, TimeUnit.SECONDS)).as("Child should terminate").isTrue();
        assertThat(child.exitValue()).withFailMessage(Files.readString(directory.resolve("stderr.txt"))).isZero();
    }

    private void awaitFile(Process child, String name) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(directory.resolve(name)) && child.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(directory.resolve(name)).withFailMessage(
                Files.readString(directory.resolve("stderr.txt"))).exists();
    }

    private Properties result() throws Exception {
        var result = new Properties();
        try (var reader = Files.newBufferedReader(directory.resolve("result.txt"), StandardCharsets.UTF_8)) {
            result.load(reader);
        }
        return result;
    }

    private static void stop(Process child) throws Exception {
        ApprovalProcessTestSupport.stop(child);
    }

    /**
     * Minimal production console client followed by a simulated server stdin consumer.
     */
    public static final class PipeChild {
        private PipeChild() {
        }

        /**
         * Reads one approval request, then consumes server commands only after approval returns.
         *
         * @param args scenario and parent-owned temporary directory
         * @throws Exception if the pipe or coordination files cannot be used
         */
        public static void main(String[] args) throws Exception {
            String mode = args[0];
            Path root = Path.of(args[1]);
            InputStream original = System.in;
            var frontend = new ZomboidConsoleApprovalFrontend(
                    new PrintWriter(Writer.nullWriter()), "timeout".equals(mode) ? 1 : 5);
            var entry = new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                    root.resolve("plugin.jar"), "a".repeat(64), 0L, 0L, "", List.of());
            long started = System.nanoTime();
            var response = frontend.request(List.of(entry));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            Files.writeString(root.resolve("result.txt"), "count=" + response.decisions().size()
                    + "\npersist=" + response.persist()
                    + "\nallow=" + (!response.decisions().isEmpty() && response.decisions().getFirst().allow())
                    + "\nmillis=" + millis + "\nsame=" + (System.in == original));
            if (!"eof".equals(mode)) {
                int available = System.in.available();
                Files.writeString(root.resolve("available.txt"), Integer.toString(available));
                Files.createFile(root.resolve("ready"));
                var server = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                String first = server.readLine();
                String second = server.readLine();
                Files.writeString(root.resolve("commands.txt"), first + "\n" + second);
                Files.writeString(root.resolve("restored.txt"), Boolean.toString(System.in == original));
            }
        }
    }
}
