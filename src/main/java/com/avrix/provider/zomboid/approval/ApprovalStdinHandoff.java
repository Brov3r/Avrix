package com.avrix.provider.zomboid.approval;

import com.avrix.utils.FatalErrors;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Transfers at most one outstanding stdin byte read from approval to the next System.in reader.
 * The request thread alone polls readiness and performs handoff; subsequent consumers use only InputStream methods.
 */
final class ApprovalStdinHandoff extends InputStream {
    private final InputStream source;
    private final Object readLock = new Object();
    private volatile CompletableFuture<Integer> pending;
    private volatile boolean reading;
    private volatile boolean handedOff;

    ApprovalStdinHandoff(InputStream source) {
        this.source = source;
    }

    boolean ready() throws IOException {
        if (pending != null) {
            return pending.isDone();
        }
        if (handedOff || source.available() > 0) {
            return !handedOff;
        }
        var result = new CompletableFuture<Integer>();
        pending = result;
        // A single byte has an unambiguous owner even when its blocking read outlives approval.
        Thread.ofVirtual().name("avrix-approval-stdin-byte").start(() -> {
            try {
                result.complete(source.read());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result.isDone();
    }

    boolean completedRead() {
        var result = pending;
        return result != null && result.isDone();
    }

    void handOff() {
        handedOff = true;
        if (pending != null) {
            synchronized (System.class) {
                if (System.in == source) {
                    System.setIn(this);
                }
            }
        }
    }

    /**
     * Reads the transferred byte first, then delegates subsequent reads to the original stream.
     *
     * @return the next unsigned byte, or {@code -1} at EOF
     * @throws IOException if the pending or delegated read fails
     */
    @Override
    public int read() throws IOException {
        synchronized (readLock) {
            reading = true;
            try {
                var result = pending;
                if (result == null) {
                    return source.read();
                }
                try {
                    int value = result.get();
                    pending = null;
                    restoreSource();
                    return value;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while receiving the approval stdin handoff");
                } catch (ExecutionException e) {
                    pending = null;
                    restoreSource();
                    FatalErrors.rethrowIfFatal(e);
                    if (e.getCause() instanceof IOException failure) {
                        throw failure;
                    }
                    throw new IOException("Approval stdin read failed", e.getCause());
                }
            } finally {
                reading = false;
            }
        }
    }

    /**
     * Returns the pending byte without blocking for additional bytes in the same bulk read.
     *
     * @param bytes destination buffer
     * @param offset first destination index
     * @param length maximum bytes to read
     * @return bytes read, or {@code -1} at EOF
     * @throws IOException if reading fails
     */
    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }
        synchronized (readLock) {
            if (pending != null) {
                int value = read();
                if (value < 0) {
                    return -1;
                }
                bytes[offset] = (byte) value;
                return 1;
            }
            reading = true;
            try {
                return source.read(bytes, offset, length);
            } finally {
                reading = false;
            }
        }
    }

    /**
     * Reports only bytes that can be obtained without waiting for the outstanding source read.
     *
     * @return a conservative count of immediately readable bytes
     * @throws IOException if the delegated readiness check fails
     */
    @Override
    public int available() throws IOException {
        var result = pending;
        // BufferedInputStream.available() can itself wait on a monitor held by its blocking read.
        if (reading || result != null && !result.isDone()) {
            return 0;
        }
        if (result != null) {
            return result.isCompletedExceptionally() || result.getNow(-1) < 0 ? 0 : 1;
        }
        return source.available();
    }

    /**
     * Reports mark support only when no byte is pending outside the source stream.
     *
     * @return whether the source can mark the current position
     */
    @Override
    public boolean markSupported() {
        return pending == null && source.markSupported();
    }

    /**
     * Marks available source bytes so CRLF probing cannot consume the next command.
     *
     * @param readLimit maximum bytes retained by the source mark
     */
    @Override
    public void mark(int readLimit) {
        synchronized (readLock) {
            if (pending == null) {
                source.mark(readLimit);
            }
        }
    }

    /**
     * Resets a source mark only when no pending byte would be reordered.
     *
     * @throws IOException if a pending byte or the source prevents resetting
     */
    @Override
    public void reset() throws IOException {
        synchronized (readLock) {
            if (pending != null) {
                throw new IOException("Cannot reset a pending stdin read");
            }
            source.reset();
        }
    }

    /**
     * Closes the original stream only when its eventual consumer explicitly closes this wrapper.
     *
     * @throws IOException if the original stream cannot be closed
     */
    @Override
    public void close() throws IOException {
        source.close();
    }

    private void restoreSource() {
        if (handedOff) {
            synchronized (System.class) {
                if (System.in == this) {
                    System.setIn(source);
                }
            }
        }
    }
}
