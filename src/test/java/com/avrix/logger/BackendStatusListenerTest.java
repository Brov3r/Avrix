package com.avrix.logger;

import ch.qos.logback.core.status.ErrorStatus;
import ch.qos.logback.core.status.InfoStatus;
import ch.qos.logback.core.status.WarnStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies quiet, bounded backend diagnostics that do not depend on redirected process streams.
 */
class BackendStatusListenerTest {

    @Test
    void shouldReportOnlyDistinctFailuresIncludingTheirCause() {
        var error = new ByteArrayOutputStream();
        var fallback = new ByteArrayOutputStream();
        var listener = new BackendStatusListener(error, fallback, StandardCharsets.UTF_8);
        listener.addStatusEvent(new InfoStatus("Starting appender", this));
        listener.addStatusEvent(new WarnStatus("Routine configuration notice", this));
        var failure = new ErrorStatus("Cannot open log file", this, new IOException("Access denied"));
        listener.addStatusEvent(failure);
        listener.addStatusEvent(failure);
        assertThat(error.toString(StandardCharsets.UTF_8)).contains("Cannot open log file", "Access denied");
        assertThat(error.toString(StandardCharsets.UTF_8).lines().count()).isEqualTo(1);
        assertThat(fallback.size()).isZero();
    }

    @Test
    void shouldFallBackToStdoutWithoutReenteringTheListener() {
        var fallback = new ByteArrayOutputStream();
        var reference = new AtomicReference<BackendStatusListener>();
        var writes = new AtomicInteger();
        OutputStream failing = new OutputStream() {
            /**
             * Simulates a backend reporting another error while its status is being handled.
             *
             * @param value ignored output byte
             * @throws IOException always because the descriptor is unavailable
             */
            @Override
            public void write(int value) throws IOException {
                writes.incrementAndGet();
                reference.get().addStatusEvent(new ErrorStatus("Recursive error", this));
                throw new IOException("Missing stderr");
            }
        };
        var listener = new BackendStatusListener(failing, fallback, StandardCharsets.UTF_8);
        reference.set(listener);
        listener.addStatusEvent(new ErrorStatus("File appender unavailable", this));
        assertThat(writes).hasValue(1);
        assertThat(fallback.toString(StandardCharsets.UTF_8)).contains("File appender unavailable")
                .doesNotContain("Recursive error");
    }

    @Test
    void shouldBoundDistinctErrorOutput() {
        var error = new ByteArrayOutputStream();
        var listener = new BackendStatusListener(error, OutputStream.nullOutputStream(), StandardCharsets.UTF_8);
        for (int index = 0; index < 100; index++) {
            listener.addStatusEvent(new ErrorStatus("Failure " + index, this));
        }
        assertThat(error.toString(StandardCharsets.UTF_8).lines().count()).isEqualTo(17);
        assertThat(error.toString(StandardCharsets.UTF_8)).contains("Further backend errors are suppressed");
    }
}
