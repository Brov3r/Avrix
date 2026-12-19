package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the child-process lifecycle of the Swing approval frontend using lightweight test entrypoints.
 */
@DisplayName("Swing approval frontend process tests")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(20)
class ZomboidSwingApprovalFrontendTest {

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("Should exchange child decisions independently of stderr diagnostics")
    void shouldReturnChildDecisions() throws Exception {
        ZomboidApprovalEntry entry = entry("a".repeat(64));
        ZomboidSwingApprovalFrontend frontend = new ZomboidSwingApprovalFrontend(
                10,
                AllowAllChild.class.getName()
        );

        try {
            ZomboidApprovalResponse response = frontend.request(List.of(entry));
            assertThat(response.persist()).isTrue();
            assertThat(response.decisions())
                    .containsExactly(new ZomboidApprovalDecision(entry.sha256(), true));
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(tempDir);
        }
    }

    @Test
    @DisplayName("Should launch a non-headless child even when the parent is headless")
    void shouldLaunchGuiChildOutsideHeadlessParent() throws Exception {
        String previous = System.getProperty("java.awt.headless");
        System.setProperty("java.awt.headless", "true");
        try {
            ZomboidApprovalEntry entry = entry("a".repeat(64));
            ZomboidSwingApprovalFrontend frontend = new ZomboidSwingApprovalFrontend(
                    10,
                    HeadlessReportingChild.class.getName()
            );

            ZomboidApprovalResponse response = frontend.request(List.of(entry));

            assertThat(response.decisions())
                    .containsExactly(new ZomboidApprovalDecision(entry.sha256(), true));
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
        } finally {
            try {
                ApprovalProcessTestSupport.stopRecordedChild(tempDir);
            } finally {
                if (previous == null) {
                    System.clearProperty("java.awt.headless");
                } else {
                    System.setProperty("java.awt.headless", previous);
                }
            }
        }
    }

    @Test
    @DisplayName("Should reject decisions for hashes outside the request")
    void shouldRejectUnknownDecision() throws Exception {
        ZomboidSwingApprovalFrontend frontend = new ZomboidSwingApprovalFrontend(
                10,
                UnknownDecisionChild.class.getName()
        );

        try {
            ZomboidApprovalResponse response = frontend.request(List.of(entry("a".repeat(64))));
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(tempDir);
        }
    }

    @Test
    @DisplayName("Should reject the whole response when a child repeats a known hash")
    void shouldRejectDuplicateDecision() throws Exception {
        var frontend = new ZomboidSwingApprovalFrontend(10, DuplicateDecisionChild.class.getName());
        try {
            var response = frontend.request(List.of(entry("a".repeat(64))));
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(tempDir);
        }
    }

    @Test
    @DisplayName("Should time out and destroy a hanging child process")
    void shouldTimeOutHangingChild() throws Exception {
        ZomboidSwingApprovalFrontend frontend = new ZomboidSwingApprovalFrontend(
                3,
                SleepingChild.class.getName()
        );

        try {
            long start = System.nanoTime();
            ZomboidApprovalResponse response = frontend.request(List.of(entry("a".repeat(64))));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            assertThat(elapsedMillis).isBetween(2500L, 10_000L);
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
            assertThat(tempDir.resolve("child.finished")).doesNotExist();
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(tempDir);
        }
    }

    @Test
    @DisplayName("Should treat a cancelled child as an empty response")
    void shouldTreatCancelAsEmpty() throws Exception {
        ZomboidSwingApprovalFrontend frontend = new ZomboidSwingApprovalFrontend(
                10,
                CancelChild.class.getName()
        );

        try {
            ZomboidApprovalResponse response = frontend.request(List.of(entry("a".repeat(64))));
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
        } finally {
            ApprovalProcessTestSupport.stopRecordedChild(tempDir);
        }
    }

    @Test
    @DisplayName("Should not start a child process for an empty batch")
    void shouldSkipEmptyBatch() throws Exception {
        String previous = System.getProperty("java.class.path");
        try {
            System.setProperty("java.class.path", previous + File.pathSeparator + tempDir);
            var frontend = new ZomboidSwingApprovalFrontend(10, EmptyBatchProbeChild.class.getName());
            assertThat(frontend.request(List.of(entry("a".repeat(64)))).decisions()).isEmpty();
            ApprovalProcessTestSupport.assertRecordedChildTerminated(tempDir);
            Files.delete(tempDir.resolve("child.ready"));
            Files.delete(tempDir.resolve("child.pid"));
            var response = frontend.request(List.of());
            assertThat(response.decisions()).isEmpty();
            assertThat(response.persist()).isFalse();
            assertThat(tempDir.resolve("child.ready")).doesNotExist();
            assertThat(tempDir.resolve("child.pid")).doesNotExist();
        } finally {
            try {
                ApprovalProcessTestSupport.stopRecordedChild(tempDir);
            } finally {
                System.setProperty("java.class.path", previous);
            }
        }
    }

    private ZomboidApprovalEntry entry(String hash) {
        return new ZomboidApprovalEntry(
                "test-mod",
                "test-plugin",
                "Test Author",
                "Test Plugin",
                "mod",
                "Test Mod",
                "",
                tempDir.resolve("plugin.jar"),
                hash,
                100L,
                0L,
                "",
                List.of()
        );
    }

    /**
     * Test child that approves every pending entry.
     */
    public static final class AllowAllChild {
        private AllowAllChild() {
        }

        /**
         * Runs the test child.
         *
         * @param args unused
         * @throws Exception if the protocol fails
         */
        public static void main(String[] args) throws Exception {
            List<ZomboidApprovalEntry> entries = ZomboidApprovalBatch.readRequest(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8)
            );
            Path root = entries.getFirst().jarPath().getParent();
            ApprovalProcessTestSupport.recordStarted(root);
            Path logging = Files.writeString(root.resolve("child-logback.xml"), """
                    <configuration>
                        <appender name="stderr" class="ch.qos.logback.core.ConsoleAppender">
                            <target>System.err</target>
                            <encoder><pattern>%msg%n</pattern></encoder>
                        </appender>
                        <root level="WARN"><appender-ref ref="stderr"/></root>
                    </configuration>
                    """, StandardCharsets.UTF_8);
            System.setProperty("logback.configurationFile", logging.toString());
            LoggerFactory.getLogger(AllowAllChild.class).warn("test child diagnostic line");
            ZomboidApprovalBatch.writeResponse(
                    new OutputStreamWriter(System.out, StandardCharsets.UTF_8),
                    new ZomboidApprovalResponse(true, entries.stream()
                            .map(entry -> new ZomboidApprovalDecision(entry.sha256(), true))
                            .toList())
            );
        }
    }

    /**
     * Test child that returns a decision for an unknown hash.
     */
    public static final class UnknownDecisionChild {
        private UnknownDecisionChild() {
        }

        /**
         * Runs the test child.
         *
         * @param args unused
         * @throws Exception if the protocol fails
         */
        public static void main(String[] args) throws Exception {
            var entries = ZomboidApprovalBatch.readRequest(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            ApprovalProcessTestSupport.recordStarted(entries.getFirst().jarPath().getParent());
            ZomboidApprovalBatch.writeResponse(
                    new OutputStreamWriter(System.out, StandardCharsets.UTF_8),
                    new ZomboidApprovalResponse(true, List.of(
                            new ZomboidApprovalDecision(entries.getFirst().sha256(), true),
                            new ZomboidApprovalDecision("f".repeat(64), true)
                    ))
            );
        }
    }

    /**
     * Test child that never answers.
     */
    public static final class SleepingChild {
        private SleepingChild() {
        }

        /**
         * Runs the test child.
         *
         * @param args unused
         * @throws Exception if the request, marker, or waiting phase fails
         */
        public static void main(String[] args) throws Exception {
            var entries = ZomboidApprovalBatch.readRequest(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            Path root = entries.getFirst().jarPath().getParent();
            ApprovalProcessTestSupport.recordStarted(root);
            Thread.sleep(30_000L);
            Files.createFile(root.resolve("child.finished"));
        }
    }

    /**
     * Test child that reports whether it inherited the headless property.
     */
    public static final class HeadlessReportingChild {
        private HeadlessReportingChild() {
        }

        /**
         * Allows the request when the child JVM is not headless.
         *
         * @param args unused
         * @throws Exception if the protocol fails
         */
        public static void main(String[] args) throws Exception {
            List<ZomboidApprovalEntry> entries = ZomboidApprovalBatch.readRequest(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8)
            );
            ApprovalProcessTestSupport.recordStarted(entries.getFirst().jarPath().getParent());
            boolean headless = Boolean.parseBoolean(System.getProperty("java.awt.headless", "false"));
            ZomboidApprovalBatch.writeResponse(
                    new OutputStreamWriter(System.out, StandardCharsets.UTF_8),
                    new ZomboidApprovalResponse(false, entries.stream()
                            .map(entry -> new ZomboidApprovalDecision(entry.sha256(), !headless))
                            .toList())
            );
        }
    }

    /**
     * Test child that exits as if the user cancelled.
     */
    public static final class CancelChild {
        private CancelChild() {
        }

        /**
         * Runs the test child.
         *
         * @param args unused
         * @throws Exception if request decoding or readiness publication fails
         */
        public static void main(String[] args) throws Exception {
            var entries = ZomboidApprovalBatch.readRequest(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            ApprovalProcessTestSupport.recordStarted(entries.getFirst().jarPath().getParent());
            System.exit(2);
        }
    }

    /**
     * Child returning contradictory decisions for the same requested hash.
     */
    public static final class DuplicateDecisionChild {
        private DuplicateDecisionChild() {
        }

        /**
         * Publishes readiness and writes a mixed duplicate response.
         *
         * @param args unused process arguments
         * @throws Exception if the request, marker, or response cannot be written
         */
        public static void main(String[] args) throws Exception {
            var entries = ZomboidApprovalBatch.readRequest(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            ApprovalProcessTestSupport.recordStarted(entries.getFirst().jarPath().getParent());
            String hash = entries.getFirst().sha256();
            ZomboidApprovalBatch.writeResponse(new OutputStreamWriter(System.out, StandardCharsets.UTF_8),
                    new ZomboidApprovalResponse(true, List.of(
                            new ZomboidApprovalDecision(hash, true), new ZomboidApprovalDecision(hash, false))));
        }
    }

    /**
     * Child publishing a launch marker before it reads any batch data.
     */
    public static final class EmptyBatchProbeChild {
        private EmptyBatchProbeChild() {
        }

        /**
         * Records a launch in the final, parent-owned classpath directory and returns an empty response.
         *
         * @param args unused process arguments
         * @throws Exception if the marker or protocol cannot be exchanged
         */
        public static void main(String[] args) throws Exception {
            String classpath = System.getProperty("java.class.path");
            Path root = Path.of(classpath.substring(classpath.lastIndexOf(File.pathSeparator) + 1));
            ApprovalProcessTestSupport.recordStarted(root);
            ZomboidApprovalBatch.readRequest(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            ZomboidApprovalBatch.writeResponse(new OutputStreamWriter(System.out, StandardCharsets.UTF_8),
                    new ZomboidApprovalResponse(false, List.of()));
        }
    }
}
