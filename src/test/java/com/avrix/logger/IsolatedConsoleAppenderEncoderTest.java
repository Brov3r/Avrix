package com.avrix.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.spi.ContextAwareBase;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Verifies encoder invocation concurrency in {@link IsolatedConsoleAppender}.
 * <p>
 * The appender serializes encoding and output under its internal lock, including direct {@code append} calls.
 * Normal logging also serializes the whole call through synchronized {@code AppenderBase.doAppend}.
 */
@DisplayName("IsolatedConsoleAppender encoder concurrency verification")
class IsolatedConsoleAppenderEncoderTest {

    private static final int THREADS = 4;
    private static final int EVENTS_PER_THREAD = 100;

    @Test
    @DisplayName("PatternLayoutEncoder output stays intact under concurrent logging")
    void standardEncoderKeepsOutputIntact() throws Exception {
        LoggerContext context = new LoggerContext();
        Logger logger = context.getLogger("verify.standard");
        logger.setAdditive(false);
        logger.setLevel(Level.INFO);

        IsolatedConsoleAppender appender = new IsolatedConsoleAppender();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        replaceStream(appender, "outStream", out);
        replaceStream(appender, "errStream", err);
        appender.setContext(context);

        PatternLayoutEncoder encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setPattern("%-5level %msg%n");
        appender.setEncoder(encoder);
        appender.start();
        logger.addAppender(appender);
        ExecutorService executor = newWorkers();
        try {
            runWorkers(executor, index -> {
                for (int event = 0; event < EVENTS_PER_THREAD; event++) {
                    logger.info(token("S", index, event));
                }
            }, null);

            assertMessages(out, "S");
            assertThat(err.size()).isZero();
            assertNoBackendErrors(context);
        } finally {
            stopWorkers(executor);
            logger.detachAppender(appender);
            appender.stop();
            context.stop();
        }
    }

    @Test
    @DisplayName("All append entry points serialize encoder calls")
    void allAppendPathsSerializeEncode() throws Exception {
        runConcurrentAppend(true);
        runConcurrentAppend(false);
    }

    private static void runConcurrentAppend(boolean directAppend) throws Exception {
        LoggerContext context = new LoggerContext();
        Logger logger = context.getLogger("verify.unsafe");
        logger.setAdditive(false);
        BlockingEncoder encoder = new BlockingEncoder();

        IsolatedConsoleAppender appender = new IsolatedConsoleAppender();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        replaceStream(appender, "outStream", out);
        replaceStream(appender, "errStream", err);
        appender.setContext(context);
        appender.setEncoder(encoder);
        appender.start();

        ExecutorService executor = newWorkers();
        try {
            runWorkers(executor, index -> {
                for (int event = 0; event < EVENTS_PER_THREAD; event++) {
                    LoggingEvent loggingEvent = new LoggingEvent(
                            "verify", logger, Level.INFO, token("U", index, event), null, null);
                    if (directAppend) {
                        appender.append(loggingEvent);
                    } else {
                        appender.doAppend(loggingEvent);
                    }
                }
            }, encoder);

            assertThat(encoder.maxConcurrent).hasValue(1);
            assertThat(encoder.calls).hasValue(THREADS * EVENTS_PER_THREAD);
            assertThat(out.size()).isEqualTo(encoder.shared.length * THREADS * EVENTS_PER_THREAD);
            assertMessages(out, "U");
            assertThat(err.size()).isZero();
            assertNoBackendErrors(context);
        } finally {
            encoder.release.countDown();
            stopWorkers(executor);
            appender.stop();
            context.stop();
        }
    }

    private static ExecutorService newWorkers() {
        // Daemon workers cannot keep the test JVM alive if a regressed lock is not interruptible.
        return Executors.newFixedThreadPool(THREADS,
                Thread.ofPlatform().daemon().name("appender-verification-", 0).factory());
    }

    private static void runWorkers(ExecutorService executor, IntConsumer action, BlockingEncoder encoder)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        Thread[] workers = new Thread[THREADS];
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < THREADS; index++) {
                int workerIndex = index;
                futures.add(executor.submit(() -> {
                    workers[workerIndex] = Thread.currentThread();
                    ready.countDown();
                    if (!start.await(remaining(deadline), TimeUnit.NANOSECONDS)) {
                        throw new AssertionError("Workers were not released before the deadline");
                    }
                    action.accept(workerIndex);
                    return null;
                }));
            }
            assertThat(ready.await(remaining(deadline), TimeUnit.NANOSECONDS))
                    .as("All appender workers should reach the start barrier").isTrue();
            start.countDown();
            if (encoder != null) {
                assertThat(encoder.entered.await(remaining(deadline), TimeUnit.NANOSECONDS))
                        .as("The encoder should be entered before checking contention").isTrue();
                while (!Arrays.stream(workers).allMatch(IsolatedConsoleAppenderEncoderTest::isInsideBlockedAppend)) {
                    for (Future<?> future : futures) {
                        if (future.isDone()) {
                            future.get(remaining(deadline), TimeUnit.NANOSECONDS);
                            fail("A worker finished before the held encoder was released");
                        }
                    }
                    assertThat(remaining(deadline)).as("All workers should contend inside append").isPositive();
                    TimeUnit.MILLISECONDS.sleep(1);
                }
                assertThat(encoder.maxConcurrent).as("The held encoder must exclude all other calls").hasValue(1);
                encoder.release.countDown();
            }
            for (Future<?> future : futures) {
                future.get(remaining(deadline), TimeUnit.NANOSECONDS);
            }
        } finally {
            start.countDown();
            if (encoder != null) {
                encoder.release.countDown();
            }
            for (Future<?> future : futures) {
                future.cancel(true);
            }
        }
    }

    private static boolean isInsideBlockedAppend(Thread worker) {
        Thread.State state = worker.getState();
        return (state == Thread.State.BLOCKED || state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                && Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
                (frame.getClassName().equals(IsolatedConsoleAppender.class.getName())
                        && frame.getMethodName().equals("append"))
                        || (frame.getClassName().equals(AppenderBase.class.getName())
                        && frame.getMethodName().equals("doAppend")));
    }

    private static long remaining(long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }

    private static void stopWorkers(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        // Never acquire the appender's locks during cleanup while a stuck worker may still own them.
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS))
                .as("All appender workers should terminate before stopping the appender").isTrue();
    }

    private static void assertMessages(ByteArrayOutputStream output, String prefix) {
        List<String> expected = expectedMessages(prefix);
        Map<String, Integer> counts = countValues(output.toString(StandardCharsets.UTF_8));
        assertThat(counts).hasSize(expected.size());
        assertThat(counts.values()).allMatch(count -> count == 1);
        assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(expected);
    }

    private static void assertNoBackendErrors(LoggerContext context) {
        assertThat(context.getStatusManager().getCopyOfStatusList())
                .noneMatch(status -> status.getLevel() == Status.ERROR);
    }

    private static Map<String, Integer> countValues(String output) {
        Map<String, Integer> counts = new HashMap<>();
        for (String line : output.split("\\R")) {
            if (!line.isBlank()) {
                counts.merge(line.substring(line.indexOf(' ') + 1).strip(), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static List<String> expectedMessages(String prefix) {
        List<String> messages = new ArrayList<>();
        for (int thread = 0; thread < THREADS; thread++) {
            for (int event = 0; event < EVENTS_PER_THREAD; event++) {
                messages.add(token(prefix, thread, event));
            }
        }
        return messages;
    }

    private static String token(String prefix, int thread, int event) {
        return prefix + thread + "-" + event + ":" + "x".repeat(16);
    }

    private static void replaceStream(IsolatedConsoleAppender appender, String name, ByteArrayOutputStream replacement)
            throws Exception {
        Field field = IsolatedConsoleAppender.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(appender, replacement);
    }

    private static final class BlockingEncoder extends ContextAwareBase implements Encoder<ILoggingEvent> {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxConcurrent = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();
        private final byte[] shared = new byte[128];
        private volatile boolean started;

        /**
         * Supplies no metadata before the first event.
         *
         * @return {@code null} because this encoder has no header
         */
        @Override
        public byte[] headerBytes() {
            return null;
        }

        /**
         * Holds encoding until contention has been observed, then formats the complete event.
         *
         * @param event logging event to encode
         * @return shared UTF-8 buffer containing the level, message, and newline padding
         * @throws AssertionError if the test does not release encoding or interrupts its worker
         */
        @Override
        public byte[] encode(ILoggingEvent event) {
            int current = active.incrementAndGet();
            maxConcurrent.accumulateAndGet(current, Math::max);
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("The encoder was not released before the deadline");
                }
                String messageText = event.getLevel() + " " + event.getFormattedMessage();
                byte[] message = messageText.getBytes(StandardCharsets.UTF_8);
                Arrays.fill(shared, (byte) '\n');
                System.arraycopy(message, 0, shared, 0, message.length);
                return shared;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Encoding was interrupted", e);
            } finally {
                active.decrementAndGet();
            }
        }

        /**
         * Supplies no metadata after the last event.
         *
         * @return {@code null} because this encoder has no footer
         */
        @Override
        public byte[] footerBytes() {
            return null;
        }

        /**
         * Enables this encoder for the appender lifecycle.
         */
        @Override
        public void start() {
            started = true;
        }

        /**
         * Marks this encoder as stopped without releasing any external resources.
         */
        @Override
        public void stop() {
            started = false;
        }

        /**
         * Reports whether this encoder is enabled.
         *
         * @return {@code true} between start and stop
         */
        @Override
        public boolean isStarted() {
            return started;
        }
    }
}
