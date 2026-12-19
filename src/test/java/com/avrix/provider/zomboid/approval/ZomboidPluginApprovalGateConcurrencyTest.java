package com.avrix.provider.zomboid.approval;

import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.provider.zomboid.ZomboidPluginApprovalGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stress test for concurrent {@code evaluate()} and {@code flushPending()} calls on
 * {@link ZomboidPluginApprovalGate}.
 * <p>
 * Every worker failure is rejected. Evaluators attempt to enter the gate while a flusher owns it,
 * and positive decisions from both warmup and concurrent work must remain approved.
 */
@DisplayName("ZomboidPluginApprovalGate concurrency verification")
@Timeout(30)
class ZomboidPluginApprovalGateConcurrencyTest {

    private static final int WARMUP_DECISIONS = 3_000;
    private static final int EVALUATOR_THREADS = 4;
    private static final int EVALUATIONS_PER_THREAD = 600;
    private static final int FLUSHER_THREADS = 2;
    private static final int DECISIONS_PER_BATCH = 5;

    @TempDir
    private Path tempDir;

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
        frontend.allowedHashes.clear();
        gate.evaluate(archive, metadata, hash(counter.incrementAndGet()));
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        CountDownLatch ready = new CountDownLatch(EVALUATOR_THREADS + FLUSHER_THREADS);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch evaluatorsDone = new CountDownLatch(EVALUATOR_THREADS);
        AtomicInteger evaluations = new AtomicInteger();
        AtomicBoolean running = new AtomicBoolean(true);
        List<Thread> threads = new ArrayList<>();

        for (int index = 0; index < EVALUATOR_THREADS; index++) {
            Thread evaluator = Thread.ofVirtual().name("verification-evaluator-" + index).unstarted(() -> {
                try {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(frontend.batchStarted.await(5, TimeUnit.SECONDS)).isTrue();
                    frontend.evaluateAttempts.countDown();
                    for (int iteration = 0; iteration < EVALUATIONS_PER_THREAD; iteration++) {
                        if (Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        gate.evaluate(archive, metadata, hash(counter.incrementAndGet()));
                        evaluations.incrementAndGet();
                    }
                } catch (Throwable throwable) {
                    failures.add(throwable);
                } finally {
                    evaluatorsDone.countDown();
                }
            });
            threads.add(evaluator);
        }
        for (int index = 0; index < FLUSHER_THREADS; index++) {
            Thread flusher = Thread.ofVirtual().name("verification-flusher-" + index).unstarted(() -> {
                try {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    while (running.get() && !Thread.currentThread().isInterrupted()) {
                        gate.flushPending();
                        Thread.sleep(1L);
                    }
                    gate.flushPending();
                } catch (Throwable throwable) {
                    failures.add(throwable);
                }
            });
            threads.add(flusher);
        }

        threads.forEach(Thread::start);
        try {
            assertThat(ready.await(5, TimeUnit.SECONDS)).as("all workers reached the start barrier").isTrue();
            start.countDown();
            assertThat(evaluatorsDone.await(15, TimeUnit.SECONDS)).as("evaluators finished").isTrue();
            running.set(false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (Thread thread : threads) {
                TimeUnit.NANOSECONDS.timedJoin(thread, Math.max(1L, deadline - System.nanoTime()));
                assertThat(thread.isAlive()).as(thread.getName()).isFalse();
            }
        } finally {
            running.set(false);
            start.countDown();
            threads.forEach(Thread::interrupt);
            boolean interrupted = Thread.interrupted();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                for (Thread thread : threads) {
                    TimeUnit.NANOSECONDS.timedJoin(thread, Math.max(1L, deadline - System.nanoTime()));
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        assertThat(failures).as("concurrent evaluate/flush failures").isEmpty();
        assertThat(evaluations).hasValue(EVALUATOR_THREADS * EVALUATIONS_PER_THREAD);
        assertThat(frontend.evaluateAttempts.getCount()).isZero();
        assertThat(frontend.coordinationSucceeded).isTrue();
        assertThat(frontend.allowedHashes).as("concurrent phase returned allow decisions").isNotEmpty();
        List<PluginApprovalGate.Status> allowedStatuses = new ArrayList<>();
        for (int value = 1; value <= WARMUP_DECISIONS; value++) {
            allowedStatuses.add(gate.evaluate(archive, metadata, hash(value)));
        }
        for (String allowed : frontend.allowedHashes) {
            allowedStatuses.add(gate.evaluate(archive, metadata, allowed));
        }
        assertThat(allowedStatuses).as("allowed hashes must remain approved")
                .allMatch(status -> status == PluginApprovalGate.Status.APPROVED);
    }

    private static String hash(int value) {
        return "%064x".formatted(value);
    }

    private enum Mode {
        /** Returns allow decisions for every pending hash in the batch. */
        ALLOW_ALL,
        /** Returns allow decisions for only the first hash in the batch. */
        LIMITED
    }

    private static final class RecordingFrontend implements ZomboidApprovalFrontend {
        private final Set<String> allowedHashes = ConcurrentHashMap.newKeySet();
        private final CountDownLatch batchStarted = new CountDownLatch(1);
        private final CountDownLatch evaluateAttempts = new CountDownLatch(EVALUATOR_THREADS);
        private final AtomicBoolean firstConcurrentBatch = new AtomicBoolean(true);
        private final AtomicBoolean coordinationSucceeded = new AtomicBoolean();
        private volatile Mode mode = Mode.LIMITED;

        /**
         * Records bounded allow batches and coordinates evaluator attempts during the first concurrent flush.
         *
         * @param pending archives in the gate-owned batch
         * @return persisted allow decisions for all or a bounded subset of the batch
         * @throws InterruptedException if worker coordination is interrupted
         */
        @Override
        public ZomboidApprovalResponse request(List<ZomboidApprovalEntry> pending) throws InterruptedException {
            if (mode == Mode.LIMITED && firstConcurrentBatch.compareAndSet(true, false)) {
                batchStarted.countDown();
                coordinationSucceeded.set(evaluateAttempts.await(5, TimeUnit.SECONDS));
                assertThat(coordinationSucceeded.get())
                        .as("evaluators attempt entry while flush owns the gate").isTrue();
            }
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
