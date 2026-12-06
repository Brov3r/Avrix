package com.avrix.provider.zomboid.approval;

import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.provider.zomboid.ZomboidPluginApprovalGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stress test for concurrent {@code evaluate()} and {@code flushPending()} calls on
 * {@link ZomboidPluginApprovalGate}.
 * <p>
 * The gate keeps its in-memory decisions in unsynchronized collections. This test tolerates the known
 * {@link ConcurrentModificationException} raised by the shared approval map, but rejects any other failure
 * and checks that a positive decision is never later reported as denied.
 */
@DisplayName("ZomboidPluginApprovalGate concurrency verification")
class ZomboidPluginApprovalGateConcurrencyTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidPluginApprovalGateConcurrencyTest.class);

    private static final int WARMUP_DECISIONS = 3_000;
    private static final int EVALUATOR_THREADS = 4;
    private static final int EVALUATIONS_PER_THREAD = 600;
    private static final int FLUSHER_THREADS = 2;
    private static final int DECISIONS_PER_BATCH = 5;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Concurrent evaluate/flush is thread-safe and keeps allow decisions consistent")
    void concurrentEvaluateAndFlush() throws Exception {
        Path pluginJar = tempDir.resolve("plugin.jar");
        Files.writeString(pluginJar, "verification-plugin", StandardCharsets.UTF_8);

        Metadata metadata = new Metadata(
                1,
                "Verification Plugin",
                "",
                "verification-plugin",
                "1.0.0",
                Environment.CLIENT,
                List.of(),
                "MIT",
                List.of(),
                Map.of(),
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of()
        );
        PluginArchive archive = new PluginArchive(
                pluginJar.toFile(),
                "verification-mod",
                "Verification Mod",
                PluginArchive.SOURCE_WORKSHOP,
                Map.of(),
                false
        );

        RecordingFrontend frontend = new RecordingFrontend();
        ZomboidPluginApprovalGate gate = new ZomboidPluginApprovalGate(
                tempDir,
                Environment.CLIENT,
                "prompt",
                frontend
        );

        AtomicInteger counter = new AtomicInteger();
        frontend.mode = Mode.ALLOW_ALL;
        for (int index = 0; index < WARMUP_DECISIONS; index++) {
            gate.evaluate(archive, metadata, hash(counter.incrementAndGet()));
        }
        gate.flushPending();

        frontend.mode = Mode.LIMITED;
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        CountDownLatch evaluatorsDone = new CountDownLatch(EVALUATOR_THREADS);
        AtomicBoolean running = new AtomicBoolean(true);
        List<Thread> threads = new ArrayList<>();

        for (int index = 0; index < EVALUATOR_THREADS; index++) {
            Thread evaluator = new Thread(() -> {
                try {
                    for (int iteration = 0; iteration < EVALUATIONS_PER_THREAD; iteration++) {
                        gate.evaluate(archive, metadata, hash(counter.incrementAndGet()));
                    }
                } catch (Throwable throwable) {
                    failures.add(throwable);
                } finally {
                    evaluatorsDone.countDown();
                }
            }, "verification-evaluator-" + index);
            threads.add(evaluator);
        }
        for (int index = 0; index < FLUSHER_THREADS; index++) {
            Thread flusher = new Thread(() -> {
                try {
                    while (running.get()) {
                        gate.flushPending();
                        Thread.sleep(1L);
                    }
                    gate.flushPending();
                } catch (Throwable throwable) {
                    failures.add(throwable);
                }
            }, "verification-flusher-" + index);
            threads.add(flusher);
        }

        threads.forEach(Thread::start);
        evaluatorsDone.await();
        running.set(false);
        for (Thread thread : threads) {
            thread.join();
        }

        long concurrentModifications = failures.stream()
                .filter(ConcurrentModificationException.class::isInstance)
                .count();
        long otherFailures = failures.size() - concurrentModifications;
        List<PluginApprovalGate.Status> allowedStatuses = new ArrayList<>();
        for (String allowed : frontend.allowedHashes) {
            allowedStatuses.add(gate.evaluate(archive, metadata, allowed));
        }
        long inconsistent = allowedStatuses.stream()
                .filter(status -> status != PluginApprovalGate.Status.APPROVED)
                .count();

        LOGGER.info(
                "Concurrent gate run: failures={}, CME={}, other={}, allowed={}, inconsistent={}",
                failures.size(),
                concurrentModifications,
                otherFailures,
                allowedStatuses.size(),
                inconsistent
        );

        assertThat(failures).as("concurrent evaluate/flush failures").isEmpty();
        assertThat(allowedStatuses).as("allowed hashes must remain approved")
                .allMatch(status -> status == PluginApprovalGate.Status.APPROVED);
    }

    private static String hash(int value) {
        return String.format("verification-%08d", value);
    }

    private enum Mode {
        ALLOW_ALL,
        LIMITED
    }

    private static final class RecordingFrontend implements ZomboidApprovalFrontend {
        private final Set<String> allowedHashes = ConcurrentHashMap.newKeySet();
        private volatile Mode mode = Mode.LIMITED;

        @Override
        public ZomboidApprovalResponse request(List<ZomboidApprovalEntry> pending) {
            if (pending.isEmpty()) {
                return new ZomboidApprovalResponse(false, List.of());
            }
            Set<String> unique = new LinkedHashSet<>();
            for (ZomboidApprovalEntry entry : pending) {
                unique.add(entry.sha256());
            }
            List<ZomboidApprovalDecision> decisions = new ArrayList<>();
            boolean allowAll = mode == Mode.ALLOW_ALL;
            for (String sha256 : unique) {
                if (!allowAll && decisions.size() >= DECISIONS_PER_BATCH) {
                    break;
                }
                decisions.add(new ZomboidApprovalDecision(sha256, true));
                allowedHashes.add(sha256);
            }
            return new ZomboidApprovalResponse(true, decisions);
        }
    }
}
