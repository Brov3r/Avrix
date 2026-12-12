package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies timeout ownership while the child JVM stops consuming its input pipe after its first entry.
 */
@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
public class SwingApprovalDeadlineTest {

    @TempDir
    private Path directory;

    /**
     * Verifies that a request larger than the pipe capacity cannot bypass the timeout.
     *
     * @throws Exception if the frontend cannot start its child JVM
     */
    @Test
    @Timeout(15)
    public void shouldTimeOutWhileSendingRequest() throws Exception {
        List<ZomboidApprovalEntry> entries = IntStream.range(0, 1024).mapToObj(index ->
                new ZomboidApprovalEntry("mod", "plugin-" + index, "Author", "Plugin", "mod", "Mod", "",
                        directory.resolve("plugin.jar"), "%064x".formatted(index), 100L, 0L, "", List.of())).toList();
        var frontend = new ZomboidSwingApprovalFrontend(3, NonReadingChild.class.getName());
        long started = System.nanoTime();

        try {
            var response = frontend.request(entries);
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isBetween(2500L, 8000L);
            ApprovalProcessTestSupport.assertRecordedChildTerminated(directory);
            assertThat(directory.resolve("child.finished")).doesNotExist();
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(directory);
        }
    }

    /**
     * Child JVM that identifies the fixture from its first entry, then leaves the oversized remainder unread.
     */
    public static final class NonReadingChild {

        private NonReadingChild() {
        }

        /**
         * Publishes its PID after the first entry and stops reading before the pipe can drain.
         *
         * @param args unused process arguments
         * @throws Exception if the request prefix or coordination files cannot be used
         */
        public static void main(String[] args) throws Exception {
            var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8), 1);
            String header = reader.readLine();
            String firstRow = reader.readLine();
            var entries = ZomboidApprovalBatch.readRequest(new StringReader(header + "\n" + firstRow + "\nEND\n"));
            Path root = entries.getFirst().jarPath().getParent();
            ApprovalProcessTestSupport.recordStarted(root);
            Thread.sleep(30_000L);
            Files.createFile(root.resolve("child.finished"));
        }
    }
}
