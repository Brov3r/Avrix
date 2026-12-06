package com.avrix.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.spi.ContextAwareBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies encoder invocation concurrency in {@link IsolatedConsoleAppender}.
 * <p>
 * The appender encodes events outside its internal lock. Normal logging still serializes the whole call because
 * {@code AppenderBase.doAppend} is synchronized, while direct {@code append} invocations are not serialized.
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
        try {
            List<String> expected = expectedMessages("S");
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> workers = new ArrayList<>();
            for (int thread = 0; thread < THREADS; thread++) {
                int index = thread;
                Thread worker = new Thread(() -> {
                    await(start);
                    for (int event = 0; event < EVENTS_PER_THREAD; event++) {
                        logger.info(token("S", index, event));
                    }
                });
                workers.add(worker);
                worker.start();
            }
            start.countDown();
            for (Thread worker : workers) {
                worker.join();
            }

            Map<String, Integer> counts = countValues(out.toString(StandardCharsets.UTF_8));
            assertThat(counts).hasSize(expected.size());
            assertThat(counts.values()).allMatch(count -> count == 1);
            assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(expected);
            assertThat(err.size()).isZero();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            context.stop();
        }
    }

    @Test
    @DisplayName("All append entry points serialize encoder calls")
    void allAppendPathsSerializeEncode() throws Exception {
        int directMax = runConcurrentAppend(true, new BlockingEncoder(THREADS, 1L));
        assertThat(directMax).isEqualTo(1);

        int doAppendMax = runConcurrentAppend(false, new BlockingEncoder(THREADS, 1L));
        assertThat(doAppendMax).isEqualTo(1);
    }

    private static int runConcurrentAppend(boolean directAppend, BlockingEncoder encoder) throws Exception {
        LoggerContext context = new LoggerContext();
        Logger logger = context.getLogger("verify.unsafe");
        logger.setAdditive(false);

        IsolatedConsoleAppender appender = new IsolatedConsoleAppender();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        replaceStream(appender, "outStream", out);
        replaceStream(appender, "errStream", err);
        appender.setContext(context);
        appender.setEncoder(encoder);
        appender.start();

        Method append = IsolatedConsoleAppender.class.getDeclaredMethod("append", ILoggingEvent.class);
        append.setAccessible(true);

        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int thread = 0; thread < THREADS; thread++) {
            int index = thread;
            Thread worker = new Thread(() -> {
                await(start);
                for (int event = 0; event < 20; event++) {
                    LoggingEvent loggingEvent = new LoggingEvent(
                            "verify",
                            logger,
                            Level.INFO,
                            token("U", index, event),
                            null,
                            null
                    );
                    if (directAppend) {
                        try {
                            append.invoke(appender, loggingEvent);
                        } catch (IllegalAccessException | InvocationTargetException e) {
                            throw new IllegalStateException(e);
                        }
                    } else {
                        appender.doAppend(loggingEvent);
                    }
                }
            });
            workers.add(worker);
            worker.start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }
        appender.stop();
        context.stop();
        return encoder.maxConcurrent.get();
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

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class BlockingEncoder extends ContextAwareBase implements Encoder<ILoggingEvent> {
        private final CountDownLatch rendezvous;
        private final long sleepMillis;
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxConcurrent = new AtomicInteger();
        private final byte[] shared = new byte[128];
        private volatile boolean started;

        private BlockingEncoder(int parties, long sleepMillis) {
            this.rendezvous = new CountDownLatch(parties);
            this.sleepMillis = sleepMillis;
        }

        @Override
        public byte[] headerBytes() {
            return null;
        }

        @Override
        public byte[] encode(ILoggingEvent event) {
            int current = active.incrementAndGet();
            maxConcurrent.accumulateAndGet(current, Math::max);
            try {
                if (sleepMillis > 0L) {
                    Thread.sleep(sleepMillis);
                } else {
                    rendezvous.countDown();
                    rendezvous.await();
                }
                byte[] message = event.getFormattedMessage().getBytes(StandardCharsets.UTF_8);
                Arrays.fill(shared, (byte) '\n');
                System.arraycopy(message, 0, shared, 0, Math.min(message.length, shared.length));
                return shared;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new byte[0];
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public byte[] footerBytes() {
            return null;
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public void stop() {
            started = false;
        }

        @Override
        public boolean isStarted() {
            return started;
        }
    }
}
