package com.avrix.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.spi.ContextAwareBase;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Branch-focused tests for {@link IsolatedConsoleAppender} lifecycle and routing edge cases.
 * <p>
 * The real stdout/stderr descriptors are replaced with in-memory buffers through reflection so
 * that the tests never write to the process console.
 */
@DisplayName("IsolatedConsoleAppender Branch Tests")
class IsolatedConsoleAppenderBranchTest {

    private LoggerContext context;
    private Logger logger;
    private IsolatedConsoleAppender appender;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;
    private StubEncoder encoder;

    @BeforeEach
    void setUp() {
        context = new LoggerContext();
        logger = context.getLogger("com.avrix.logger.branch");
        appender = new IsolatedConsoleAppender();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        replaceField(appender, "outStream", out);
        replaceField(appender, "errStream", err);
        appender.setContext(context);
        encoder = new StubEncoder();
    }

    @AfterEach
    void tearDown() {
        if (appender.isStarted()) {
            appender.stop();
        }
        context.stop();
    }

    @Test
    @DisplayName("Should route events below, at, and above the error threshold")
    void shouldRouteEventsAroundErrorThreshold() {
        encoder.payload = event -> event.getLevel().toString().getBytes(StandardCharsets.UTF_8);
        appender.setEncoder(encoder);
        appender.setErrorLevel("ERROR");
        appender.start();

        appender.append(event(Level.TRACE, "trace"));
        appender.append(event(Level.DEBUG, "debug"));
        appender.append(event(Level.INFO, "info"));
        appender.append(event(Level.WARN, "warn"));
        appender.append(event(Level.ERROR, "error"));

        assertThat(outText()).isEqualTo("TRACEDEBUGINFOWARN");
        assertThat(errText()).isEqualTo("ERROR");
        assertThat(encoder.encodeCount).isEqualTo(5);
    }

    @Test
    @DisplayName("Should not restart an encoder that is already started")
    void shouldNotRestartStartedEncoder() {
        encoder.start();
        appender.setEncoder(encoder);

        appender.start();

        assertThat(encoder.startCount).isEqualTo(1);
        assertThat(appender.isStarted()).isTrue();
    }

    @Test
    @DisplayName("Should ignore stop when the appender is not started")
    void shouldIgnoreStopWhenNotStarted() {
        appender.setEncoder(encoder);

        assertThatCode(appender::stop).doesNotThrowAnyException();
        assertThatCode(appender::stop).doesNotThrowAnyException();

        assertThat(appender.isStarted()).isFalse();
        assertThat(encoder.stopCount).isZero();
    }

    @Test
    @DisplayName("Should skip encoder stop when the encoder is not started")
    void shouldSkipStoppingAlreadyStoppedEncoder() {
        StubEncoder replacement = new StubEncoder();
        appender.setEncoder(encoder);
        appender.start();
        appender.setEncoder(replacement);

        appender.stop();

        assertThat(replacement.stopCount).isZero();
        assertThat(appender.isStarted()).isFalse();
    }

    @Test
    @DisplayName("Should report a flush failure during shutdown")
    void shouldReportFlushFailureDuringStop() {
        appender.setEncoder(encoder);
        appender.start();
        replaceField(appender, "outStream", new OutputStream() {
            /**
             * Accepts and discards bytes so only flush fails.
             *
             * @param value ignored output byte
             */
            @Override
            public void write(int value) {
            }

            /**
             * Simulates an unavailable descriptor during shutdown.
             *
             * @throws IOException always because the simulated descriptor cannot flush
             */
            @Override
            public void flush() throws IOException {
                throw new IOException("flush failure");
            }
        });

        appender.stop();

        assertThat(appender.isStarted()).isFalse();
        assertThat(errorStatusMessages())
                .anySatisfy(message -> assertThat(message)
                        .contains("Failed to flush output streams during appender shutdown"));
    }

    @Test
    @DisplayName("Should report a header write failure without aborting start")
    void shouldReportHeaderWriteFailure() {
        encoder.header = "HEAD".getBytes(StandardCharsets.UTF_8);
        appender.setEncoder(encoder);
        replaceField(appender, "outStream", new OutputStream() {
            /**
             * Rejects the encoder header during appender startup.
             *
             * @param value ignored output byte
             * @throws IOException always because metadata cannot be written
             */
            @Override
            public void write(int value) throws IOException {
                throw new IOException("write failure");
            }
        });

        appender.start();

        assertThat(appender.isStarted()).isTrue();
        assertThat(errorStatusMessages())
                .anySatisfy(message -> assertThat(message)
                        .contains("Failed to write metadata bytes to output stream"));
    }

    @Test
    @DisplayName("Should report a write failure during append")
    void shouldReportWriteFailureDuringAppend() {
        appender.setEncoder(encoder);
        appender.start();
        replaceField(appender, "errStream", new OutputStream() {
            /**
             * Rejects an error event sent to the isolated error descriptor.
             *
             * @param value ignored output byte
             * @throws IOException always because the simulated descriptor rejects writes
             */
            @Override
            public void write(int value) throws IOException {
                throw new IOException("write failure");
            }
        });
        encoder.payload = event -> "payload".getBytes(StandardCharsets.UTF_8);

        appender.append(event(Level.ERROR, "failing"));

        assertThat(errorStatusMessages())
                .anySatisfy(message -> assertThat(message)
                        .contains("Failed to write log event directly to isolated console descriptors"));
    }

    private LoggingEvent event(Level level, String message) {
        return new LoggingEvent(
                "com.avrix.logger.IsolatedConsoleAppenderBranchTest",
                logger, level, message, null, null);
    }

    private String outText() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String errText() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private List<String> errorStatusMessages() {
        return context.getStatusManager().getCopyOfStatusList().stream()
                .filter(status -> status.getLevel() == Status.ERROR)
                .map(Status::getMessage)
                .toList();
    }

    private static void replaceField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to replace field " + name, e);
        }
    }

    /**
     * Minimal configurable encoder used to observe appender behavior without touching real console streams.
     */
    private static final class StubEncoder extends ContextAwareBase implements Encoder<ILoggingEvent> {

        private byte[] header;
        private Function<ILoggingEvent, byte[]> payload = event -> null;
        private boolean started;
        private int encodeCount;
        private int startCount;
        private int stopCount;

        /**
         * Supplies the configured startup metadata.
         *
         * @return configured header bytes, or {@code null} for no header
         */
        @Override
        public byte[] headerBytes() {
            return header;
        }

        /**
         * Counts an encoding request and supplies its configured payload.
         *
         * @param event logging event passed to the payload function
         * @return payload bytes, which may be empty or {@code null}
         */
        @Override
        public byte[] encode(ILoggingEvent event) {
            encodeCount++;
            return payload.apply(event);
        }

        /**
         * Supplies no metadata during shutdown.
         *
         * @return {@code null} because this fixture has no footer
         */
        @Override
        public byte[] footerBytes() {
            return null;
        }

        /**
         * Counts a start request and enables this encoder.
         */
        @Override
        public void start() {
            startCount++;
            started = true;
        }

        /**
         * Counts a stop request and disables this encoder.
         */
        @Override
        public void stop() {
            stopCount++;
            started = false;
        }

        /**
         * Reports the encoder lifecycle state.
         *
         * @return {@code true} after start and before stop
         */
        @Override
        public boolean isStarted() {
            return started;
        }
    }
}
