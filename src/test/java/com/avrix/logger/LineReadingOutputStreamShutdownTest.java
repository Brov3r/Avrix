package com.avrix.logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies tail draining in child JVMs without closing streams needed by other shutdown hooks.
 */
class LineReadingOutputStreamShutdownTest {

    @TempDir
    private Path directory;

    @Test
    void shouldDrainTailAndAcceptLateShutdownHookWrites() throws Exception {
        Path result = directory.resolve("tail.txt");
        runProbe(result, "normal");
        assertThat(Files.readString(result)).isEqualTo("tail 🌍 late 🌍");
    }

    @Test
    void shouldNotHangShutdownWhenTheConsumerIsBlocked() throws Exception {
        runProbe(directory.resolve("blocked.txt"), "blocked");
    }

    private void runProbe(Path result, String mode) throws Exception {
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        String classpath = Path.of(LineReadingOutputStream.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()) + File.pathSeparator
                + Path.of(ExitProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-cp", classpath, ExitProbe.class.getName(), result.toString(), mode)
                .redirectErrorStream(true).redirectOutput(directory.resolve(mode + ".log").toFile()).start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * Exercises shutdown without loading the game or the logging backend.
     */
    public static final class ExitProbe {

        private ExitProbe() {
        }

        /**
         * Leaves a partial line pending and exits without closing its stream.
         *
         * @param args output path and blocked-consumer mode
         */
        public static void main(String[] args) {
            Path output = Path.of(args[0]);
            boolean blocked = "blocked".equals(args[1]);
            CountDownLatch drained = new CountDownLatch(1);
            var stream = new LineReadingOutputStream(line -> {
                try {
                    if (blocked) {
                        new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                    }
                    Files.writeString(output, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    drained.countDown();
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }, StandardCharsets.UTF_8, false);
            System.setOut(new PrintStream(stream, true, StandardCharsets.UTF_8));
            System.out.print("tail 🌍");
            if (!blocked) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        if (drained.await(5, TimeUnit.SECONDS)) {
                            System.out.print(" late 🌍");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            System.exit(0);
        }
    }
}
