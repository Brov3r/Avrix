package com.avrix.provider.zomboid.approval;

import com.avrix.provider.zomboid.approval.ui.ApprovalTable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import javax.swing.JDialog;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.event.WindowEvent;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for the standalone approval entrypoint under headless and bundled-JRE conditions.
 * <p>
 * Bundled-JRE tests require {@code -Davrix.test.game.dir}; the GUI test additionally requires
 * {@code -Davrix.test.approval.ui=true} and a non-headless desktop.
 */
@Timeout(40)
@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class ZomboidSwingApprovalMainTest {

    @TempDir
    private Path directory;

    @Test
    void shouldReturnEmptyResponseWhenHeadless() throws Exception {
        ProcessResult result = run(javaExecutable(Path.of(System.getProperty("java.home"))), request());

        assertEmptyResponse(result);
    }

    @Test
    void shouldRunWithBundledGameJre() throws Exception {
        Path gameJava = gameJreExecutable();

        ProcessResult result = run(gameJava, request());

        assertEmptyResponse(result);
    }

    @Test
    void shouldStartWindowWithBundledGameJre() throws Exception {
        Assumptions.assumeTrue(
                Boolean.getBoolean("avrix.test.approval.ui"),
                "Approval UI test is opt-in; pass -Davrix.test.approval.ui=true"
        );
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "No desktop is available");
        Path gameJava = gameJreExecutable();

        Process process = start(gameJava, "-Djava.awt.headless=false", request(), GuiProbeChild.class);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(directory.resolve("child.ready")) && process.isAlive()
                    && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(directory.resolve("child.ready")).withFailMessage(stderr()).exists();
            assertThat(Files.readString(directory.resolve("child.pid"))).isEqualTo(Long.toString(process.pid()));
            assertThat(process.isAlive()).as("visible approval dialog awaits cancellation").isTrue();
            Files.createFile(directory.resolve("close"));
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("window cancellation terminates the child").isTrue();
            assertEmptyResponse(result(process));
        } finally {
            ApprovalProcessTestSupport.stop(process);
        }
    }

    private ProcessResult run(Path javaExecutable, String request) throws Exception {
        Process process = start(javaExecutable, "-Djava.awt.headless=true", request, ZomboidSwingApprovalMain.class);
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).withFailMessage(stderr()).isTrue();
            return result(process);
        } finally {
            ApprovalProcessTestSupport.stop(process);
        }
    }

    private ProcessResult result(Process process) throws Exception {
        return new ProcessResult(process.exitValue(),
                Files.readString(directory.resolve("stdout.txt"), StandardCharsets.UTF_8), stderr());
    }

    private String stderr() throws Exception {
        return Files.readString(directory.resolve("stderr.txt"), StandardCharsets.UTF_8);
    }

    private static void assertEmptyResponse(ProcessResult result) throws Exception {
        assertThat(result.exitCode()).withFailMessage(result.stderr()).isZero();
        assertThat(ZomboidApprovalBatch.readResponse(new StringReader(result.stdout())))
                .isEqualTo(new ZomboidApprovalResponse(false, List.of()));
        assertThat(result.stdout().lines()).containsExactly("RESP\t1", "PERSIST\t0", "END");
    }

    private Process start(Path javaExecutable, String headless, String request, Class<?> main) throws Exception {
        Path input = Files.writeString(directory.resolve("request.txt"), request, StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(
                javaExecutable.toString(),
                headless,
                "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8",
                "-cp",
                ApprovalProcessTestSupport.childClasspath(),
                main.getName(),
                directory.toString()
        );
        return builder.directory(directory.toFile())
                .redirectInput(input.toFile())
                .redirectOutput(directory.resolve("stdout.txt").toFile())
                .redirectError(directory.resolve("stderr.txt").toFile())
                .start();
    }

    private static Path gameJreExecutable() {
        String gameDir = System.getProperty("avrix.test.game.dir");
        Assumptions.assumeTrue(
                gameDir != null && !gameDir.isBlank(),
                "Set -Davrix.test.game.dir to the Project Zomboid installation directory"
        );
        Path gameJava = javaExecutable(Path.of(gameDir).resolve("jre64"));
        Assumptions.assumeTrue(
                Files.isRegularFile(gameJava),
                "Project Zomboid bundled JRE not available: " + gameJava
        );
        return gameJava;
    }

    private String request() throws Exception {
        ZomboidApprovalEntry entry = new ZomboidApprovalEntry(
                "test-mod",
                "test-plugin",
                "Test Author",
                "Test Plugin",
                "mod",
                "Test Mod",
                "",
                directory.resolve("approval-test.jar"),
                "a".repeat(64),
                1024L,
                0L,
                "",
                List.of("test.mixin.SampleMixin")
        );
        StringWriter writer = new StringWriter();
        ZomboidApprovalBatch.writeRequest(writer, List.of(entry));
        return writer.toString();
    }

    private static Path javaExecutable(Path javaHome) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return javaHome.resolve("bin").resolve(windows ? "java.exe" : "java");
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {
    }

    /**
     * Observes the real standalone approval dialog on the EDT and closes it on the parent's request.
     */
    public static final class GuiProbeChild {
        private GuiProbeChild() {
        }

        /**
         * Runs the production entrypoint with an EDT observer for its visible approval table.
         *
         * @param args parent-owned coordination directory
         * @throws Exception if the observer cannot be installed on the EDT
         */
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            SwingUtilities.invokeAndWait(() -> {
                var timer = new Timer(25, null);
                timer.addActionListener(event -> {
                    for (Window window : Window.getWindows()) {
                        if (window instanceof JDialog dialog && dialog.isShowing() && findTable(dialog) != null) {
                            try {
                                if (!Files.exists(root.resolve("child.ready"))) {
                                    ApprovalProcessTestSupport.recordStarted(root);
                                }
                                if (Files.exists(root.resolve("close"))) {
                                    timer.stop();
                                    dialog.dispatchEvent(new WindowEvent(dialog, WindowEvent.WINDOW_CLOSING));
                                }
                            } catch (Exception failure) {
                                timer.stop();
                                throw new IllegalStateException("Cannot coordinate approval window", failure);
                            }
                        }
                    }
                });
                timer.start();
            });
            ZomboidSwingApprovalMain.main(new String[0]);
        }

        private static ApprovalTable findTable(Container parent) {
            for (Component component : parent.getComponents()) {
                if (component instanceof ApprovalTable table && table.getRowCount() == 1) {
                    return table;
                }
                if (component instanceof Container container) {
                    ApprovalTable table = findTable(container);
                    if (table != null) {
                        return table;
                    }
                }
            }
            return null;
        }
    }
}
