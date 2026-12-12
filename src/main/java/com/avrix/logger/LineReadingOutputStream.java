package com.avrix.logger;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Decodes a byte stream incrementally and emits lines separated by CR, LF, or CRLF.
 * <p>
 * Ordinary lines are delivered whole. Long lines are delivered in lossless chunks of approximately one MiB of
 * character storage, without separating surrogate pairs. Consumer callbacks run outside the buffer lock.
 * During JVM shutdown, buffered text is drained without closing this stream or any provider resources.
 */
public final class LineReadingOutputStream extends OutputStream {

    private static final int INITIAL_CAPACITY = 256;
    private static final int MAX_BUFFERED_BYTES = 1024 * 1024;
    private static final int DECODE_CAPACITY = 8192;
    private static final Set<LineReadingOutputStream> LIVE_STREAMS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static boolean shutdownHookRegistered;
    private static volatile boolean shuttingDown;

    private final ReentrantLock lock = new ReentrantLock();
    private final Consumer<String> lineConsumer;
    private final CharsetDecoder decoder;
    private final boolean flushPartialLines;
    private final ByteBuffer input = ByteBuffer.allocate(DECODE_CAPACITY);
    private final CharBuffer decoded = CharBuffer.allocate(DECODE_CAPACITY);

    private byte[] buf = new byte[INITIAL_CAPACITY];
    private int count = 0;
    private boolean lastWasCR = false;
    private boolean lineHasOutput;

    /**
     * Constructs a new {@link LineReadingOutputStream} with a specified line consumer and character encoding.
     *
     * @param lineConsumer the consumer that receives emitted text lines, cannot be null
     * @param charset      the character encoding used to decode raw bytes, cannot be null
     * @throws NullPointerException if {@code lineConsumer} or {@code charset} is null
     */
    public LineReadingOutputStream(Consumer<String> lineConsumer, Charset charset) {
        this(lineConsumer, charset, true);
    }

    /**
     * Constructs a stream with an explicit partial-line flush policy.
     * <p>
     * Disable partial-line flushing when wrapping this stream in an auto-flushing {@link PrintStream}.
     * Automatic flushes then preserve incomplete lines until a delimiter, the chunk limit, close, or JVM shutdown.
     * Incomplete encoded characters are preserved across writes and flushes.
     *
     * @param lineConsumer consumer receiving decoded lines
     * @param charset encoding used by the producer
     * @param flushPartialLines whether {@link #flush()} emits a buffered partial line
     * @throws NullPointerException if the consumer or charset is null
     */
    public LineReadingOutputStream(Consumer<String> lineConsumer, Charset charset, boolean flushPartialLines) {
        this.lineConsumer = Objects.requireNonNull(lineConsumer, "lineConsumer cannot be null");
        this.decoder = Objects.requireNonNull(charset, "charset cannot be null").newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        this.flushPartialLines = flushPartialLines;
        registerShutdownDrain(this);
    }

    /**
     * Constructs a new {@link LineReadingOutputStream} using standard UTF-8 charset.
     *
     * @param lineConsumer the consumer that receives emitted text lines, cannot be null
     * @throws NullPointerException if {@code lineConsumer} is null
     */
    public LineReadingOutputStream(Consumer<String> lineConsumer) {
        this(lineConsumer, StandardCharsets.UTF_8);
    }

    /**
     * Writes a byte, delivering complete lines or bounded chunks of a long line.
     *
     * @param b the byte value to write (lower 8 bits)
     */
    @Override
    public void write(int b) {
        List<String> lines = new ArrayList<>();
        lock.lock();
        try {
            input.put((byte) b);
            decodeLocked(false, lines);
            if (shuttingDown) {
                emitLocked(false, lines);
            }
        } finally {
            lock.unlock();
        }
        lines.forEach(lineConsumer);
    }

    /**
     * Writes bytes, delivering decoded lines and bounded chunks without retaining the entire input.
     *
     * @param bytes  the source byte array
     * @param offset the starting offset in the array
     * @param length the number of bytes to write
     * @throws NullPointerException      if {@code bytes} is null
     * @throws IndexOutOfBoundsException if {@code offset} or {@code length} is negative,
     *                                   or if {@code offset + length} exceeds array bounds
     */
    @Override
    public void write(byte[] bytes, int offset, int length) {
        Objects.requireNonNull(bytes, "bytes cannot be null");
        Objects.checkFromIndexSize(offset, length, bytes.length);

        if (length == 0) {
            return;
        }

        int end = offset + length;
        while (offset < end) {
            List<String> lines = new ArrayList<>();
            lock.lock();
            try {
                int copied = Math.min(input.remaining(), end - offset);
                input.put(bytes, offset, copied);
                offset += copied;
                decodeLocked(false, lines);
                if (shuttingDown) {
                    emitLocked(false, lines);
                }
            } finally {
                lock.unlock();
            }
            lines.forEach(lineConsumer);
        }
    }

    /**
     * Emits the buffered remainder when partial-line flushing is enabled.
     * <p>
     * In delimiter-only mode this method preserves buffered text and CRLF state until JVM shutdown.
     * Flushing never separates a CR/LF pair, so a flush between {@code \r} and {@code \n}
     * does not emit a spurious empty line.
     */
    @Override
    public void flush() {
        if (flushPartialLines || shuttingDown) {
            flushPartialLine();
        }
    }

    private void flushPartialLine() {
        List<String> lines = new ArrayList<>();
        lock.lock();
        try {
            emitLocked(false, lines);
        } finally {
            lock.unlock();
        }
        lines.forEach(lineConsumer);
    }

    /**
     * Finishes decoding pending bytes, delivers the remainder, and unregisters the shutdown drain.
     * Malformed trailing bytes are replaced using the configured charset's replacement text.
     */
    @Override
    public void close() {
        List<String> lines = new ArrayList<>();
        lock.lock();
        try {
            decodeLocked(true, lines);
            emitLocked(false, lines);
            decoder.reset();
        } finally {
            lock.unlock();
        }
        synchronized (LIVE_STREAMS) {
            LIVE_STREAMS.remove(this);
        }
        lines.forEach(lineConsumer);
    }

    /**
     * Keeps undecoded bytes and decoder state across calls, including UTF-16 BOMs and stateful encodings.
     */
    private void decodeLocked(boolean endOfInput, List<String> lines) {
        input.flip();
        boolean overflow;
        do {
            overflow = decoder.decode(input, decoded, endOfInput).isOverflow();
            consumeDecodedLocked(lines);
        }
        while (overflow);
        input.compact();
        if (endOfInput) {
            do {
                overflow = decoder.flush(decoded).isOverflow();
                consumeDecodedLocked(lines);
            }
            while (overflow);
        }
    }

    private void consumeDecodedLocked(List<String> lines) {
        decoded.flip();
        while (decoded.hasRemaining()) {
            char character = decoded.get();
            if (character == '\r') {
                emitLocked(true, lines);
                lastWasCR = true;
            } else if (character == '\n') {
                if (!lastWasCR) {
                    emitLocked(true, lines);
                }
                lastWasCR = false;
            } else {
                lastWasCR = false;
                if (count + 2 > buf.length) {
                    buf = Arrays.copyOf(buf, Math.min(buf.length * 2, MAX_BUFFERED_BYTES + 2));
                }
                // Fixed-width UTF-16 storage keeps the memory bound independent of the producer's encoding.
                buf[count++] = (byte) (character >>> 8);
                buf[count++] = (byte) character;
                if (count >= MAX_BUFFERED_BYTES && !Character.isHighSurrogate(character)) {
                    emitLocked(false, lines);
                }
            }
        }
        decoded.clear();
    }

    /**
     * Suppresses the artificial empty remainder after a chunk ending exactly at a delimiter.
     */
    private void emitLocked(boolean delimiter, List<String> lines) {
        if (count > 0) {
            // A decoder may fill its output buffer immediately before the low surrogate.
            char last = (char) (((buf[count - 2] & 0xff) << 8) | (buf[count - 1] & 0xff));
            int emitted = !delimiter && Character.isHighSurrogate(last) ? count - 2 : count;
            if (emitted > 0) {
                lines.add(new String(buf, 0, emitted, StandardCharsets.UTF_16BE));
                lineHasOutput = true;
                count -= emitted;
                if (count > 0) {
                    buf[0] = buf[emitted];
                    buf[1] = buf[emitted + 1];
                } else if (buf.length > INITIAL_CAPACITY) {
                    buf = new byte[INITIAL_CAPACITY];
                }
            }
        } else if (delimiter && !lineHasOutput) {
            lines.add("");
        }
        if (delimiter) {
            lineHasOutput = false;
        }
    }

    /**
     * Registers only weak references so abandoned utility streams are not retained until process exit.
     */
    private static void registerShutdownDrain(LineReadingOutputStream stream) {
        synchronized (LIVE_STREAMS) {
            LIVE_STREAMS.add(stream);
            if (!shutdownHookRegistered && !shuttingDown) {
                try {
                    Runtime.getRuntime().addShutdownHook(new Thread(
                            LineReadingOutputStream::drainOnShutdown, "avrix-log-drain"));
                    shutdownHookRegistered = true;
                } catch (IllegalStateException shuttingDownAlready) {
                    shuttingDown = true;
                }
            }
        }
    }

    /**
     * Enables immediate draining for late shutdown-hook writes without closing shared resources.
     */
    private static void drainOnShutdown() {
        shuttingDown = true;
        List<LineReadingOutputStream> streams;
        synchronized (LIVE_STREAMS) {
            streams = new ArrayList<>(LIVE_STREAMS);
        }
        List<Thread> drains = new ArrayList<>();
        for (LineReadingOutputStream stream : streams) {
            drains.add(Thread.ofVirtual().name("avrix-log-tail").start(stream::flushPartialLine));
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        for (Thread drain : drains) {
            try {
                drain.join(Duration.ofNanos(Math.max(0L, deadline - System.nanoTime())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

}
