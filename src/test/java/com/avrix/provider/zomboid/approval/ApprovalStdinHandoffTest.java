package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies byte ownership, nonblocking availability, errors, and replacement guards during stdin handoff.
 */
@ResourceLock("System.in")
@Timeout(10)
class ApprovalStdinHandoffTest {
    @Test
    void shouldFailClosedOnProductionReadErrorWithoutClosingStdin() {
        InputStream original = System.in;
        var source = new BlockingInput("", true);
        try {
            System.setIn(source);
            source.release.countDown();
            var frontend = new ZomboidConsoleApprovalFrontend(new PrintWriter(new StringWriter()), 5);
            var entry = new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                    Path.of("plugin.jar"), "a".repeat(64), 0L, 0L, "", List.of());

            var response = frontend.request(List.of(entry));

            assertThat(response.decisions()).isEmpty();
            assertThat(System.in).isSameAs(source);
            assertThat(source.closed).isFalse();
        } finally {
            source.release.countDown();
            System.setIn(original);
        }
    }

    @Test
    void shouldTransferAnInterruptedApprovalWithoutStealingItsFollowingCommand() throws Exception {
        InputStream original = System.in;
        var source = new BlockingInput("status\n", false);
        try {
            System.setIn(source);
            var frontend = new ZomboidConsoleApprovalFrontend(new PrintWriter(new StringWriter()), 5);
            var entry = new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                    Path.of("plugin.jar"), "a".repeat(64), 0L, 0L, "", List.of());
            var response = new AtomicReference<ZomboidApprovalResponse>();
            var interrupted = new AtomicBoolean();
            Thread approval = Thread.ofVirtual().start(() -> {
                response.set(frontend.request(List.of(entry)));
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            assertThat(source.started.await(2, TimeUnit.SECONDS)).isTrue();
            approval.interrupt();
            approval.join(2000L);

            assertThat(approval.isAlive()).isFalse();
            assertThat(interrupted).isTrue();
            assertThat(response.get().decisions()).isEmpty();
            source.release.countDown();
            assertThat(System.in.readNBytes(7)).isEqualTo("status\n".getBytes(StandardCharsets.UTF_8));
            assertThat(source.backgroundReads).hasValue(1);
            assertThat(source.closed).isFalse();
        } finally {
            source.release.countDown();
            System.setIn(original);
        }
    }

    @Test
    void shouldTransferExactlyOneReadAndThenDelegateBulkInput() throws Exception {
        var source = new BlockingInput("status\nsave\n", false);
        InputStream original = System.in;
        try {
            System.setIn(source);
            var handoff = new ApprovalStdinHandoff(source);
            assertThat(handoff.ready()).isFalse();
            assertThat(source.started.await(2, TimeUnit.SECONDS)).isTrue();
            handoff.handOff();

            assertThat(System.in).isSameAs(handoff);
            assertThat(System.in.available()).isZero();
            assertThat(source.backgroundReads).hasValue(1);
            source.release.countDown();
            assertThat(handoff.readNBytes(12)).isEqualTo("status\nsave\n".getBytes(StandardCharsets.UTF_8));
            assertThat(System.in).isSameAs(source);
            assertThat(source.backgroundReads).hasValue(1);
            assertThat(source.closed).isFalse();
        } finally {
            source.release.countDown();
            System.setIn(original);
        }
    }

    @Test
    void shouldNotReplaceAnotherStdinBeforeOrAfterHandoff() throws Exception {
        InputStream original = System.in;
        try {
            for (boolean replaceBefore : new boolean[]{true, false}) {
                var source = new BlockingInput("x", false);
                var replacement = new ByteArrayInputStream("other".getBytes(StandardCharsets.UTF_8));
                try {
                    System.setIn(source);
                    var handoff = new ApprovalStdinHandoff(source);
                    handoff.ready();
                    assertThat(source.started.await(2, TimeUnit.SECONDS)).isTrue();
                    if (replaceBefore) {
                        System.setIn(replacement);
                    }
                    handoff.handOff();
                    if (!replaceBefore) {
                        System.setIn(replacement);
                    }
                    source.release.countDown();

                    assertThat(handoff.read()).isEqualTo('x');
                    assertThat(System.in).isSameAs(replacement);
                    assertThat(replacement.readAllBytes()).isEqualTo("other".getBytes(StandardCharsets.UTF_8));
                } finally {
                    source.release.countDown();
                }
            }
        } finally {
            System.setIn(original);
        }
    }

    @Test
    void shouldRetainPendingByteWhenItsConsumerIsInterrupted() throws Exception {
        InputStream original = System.in;
        var source = new BlockingInput("x", false);
        try {
            System.setIn(source);
            var handoff = new ApprovalStdinHandoff(source);
            handoff.ready();
            assertThat(source.started.await(2, TimeUnit.SECONDS)).isTrue();
            handoff.handOff();
            var failure = new AtomicReference<Throwable>();
            var interrupted = new AtomicBoolean();
            Thread consumer = Thread.ofVirtual().start(() -> {
                Thread.currentThread().interrupt();
                try {
                    handoff.read();
                } catch (Throwable exception) {
                    failure.set(exception);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            consumer.join(2000L);

            assertThat(consumer.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedIOException.class);
            assertThat(interrupted).isTrue();
            source.release.countDown();
            assertThat(handoff.read()).isEqualTo('x');
            assertThat(System.in).isSameAs(source);
        } finally {
            source.release.countDown();
            System.setIn(original);
        }
    }

    @Test
    void shouldTransferReadFailureWithoutClosingOrReplacingTheSource() throws Exception {
        InputStream original = System.in;
        var source = new BlockingInput("", true);
        try {
            System.setIn(source);
            var handoff = new ApprovalStdinHandoff(source);
            handoff.ready();
            assertThat(source.started.await(2, TimeUnit.SECONDS)).isTrue();
            handoff.handOff();
            source.release.countDown();

            assertThatThrownBy(handoff::read).isInstanceOf(IOException.class).hasMessage("read failure");
            assertThat(System.in).isSameAs(source);
            assertThat(source.closed).isFalse();
        } finally {
            source.release.countDown();
            System.setIn(original);
        }
    }

    private static final class BlockingInput extends InputStream {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger backgroundReads = new AtomicInteger();
        private final ByteArrayInputStream bytes;
        private final boolean fail;
        private volatile boolean waiting;
        private boolean closed;

        private BlockingInput(String text, boolean fail) {
            bytes = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
            this.fail = fail;
        }

        /**
         * Blocks only the approval worker, then returns one source byte or an injected error.
         *
         * @return the next byte or EOF
         * @throws IOException if the test read fails or its coordination is interrupted
         */
        @Override
        public int read() throws IOException {
            if (Thread.currentThread().getName().equals("avrix-approval-stdin-byte")) {
                backgroundReads.incrementAndGet();
                waiting = true;
                started.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("Test did not release stdin");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Test stdin interrupted");
                } finally {
                    waiting = false;
                }
            }
            if (fail) {
                throw new IOException("read failure");
            }
            return bytes.read();
        }

        /**
         * Rejects attempts to inspect the blocked source instead of its pending-byte wrapper.
         *
         * @return readable source bytes after the worker finishes, otherwise zero before it starts
         */
        @Override
        public int available() {
            if (waiting) {
                throw new AssertionError("A pending read owns the source readiness monitor");
            }
            return started.getCount() > 0 ? 0 : bytes.available();
        }

        /**
         * Records an explicit consumer close without affecting test coordination.
         */
        @Override
        public void close() {
            closed = true;
        }
    }
}
