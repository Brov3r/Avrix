package com.avrix.logger;

import ch.qos.logback.core.status.Status;
import ch.qos.logback.core.status.StatusListener;
import com.avrix.utils.DisplayText;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.HashSet;
import java.util.Set;

/**
 * Reports backend errors directly to OS descriptors without entering the logging pipeline.
 * Normal startup statuses are ignored and repeated failures are reported only once.
 * At most sixteen distinct failures and one suppression notice are written per listener.
 */
public final class BackendStatusListener implements StatusListener {

    private static final int MAX_FAILURES = 16;
    private static final int MAX_MESSAGE_LENGTH = 4096;

    private final OutputStream errorStream;
    private final OutputStream fallbackStream;
    private final Charset charset;
    private final Set<String> reported = new HashSet<>();
    private boolean reporting;
    private boolean limitReported;
    private boolean writable = true;

    /**
     * Creates a listener using raw process stderr and stdout descriptors.
     */
    public BackendStatusListener() {
        this(new FileOutputStream(FileDescriptor.err), new FileOutputStream(FileDescriptor.out), System.err.charset());
    }

    BackendStatusListener(OutputStream errorStream, OutputStream fallbackStream, Charset charset) {
        this.errorStream = errorStream;
        this.fallbackStream = fallbackStream;
        this.charset = charset;
    }

    /**
     * Reports a distinct backend error without forwarding it to SLF4J or redirected streams.
     *
     * @param status backend status event, or null
     */
    @Override
    public synchronized void addStatusEvent(Status status) {
        if (status == null || status.getLevel() < Status.ERROR || !writable || reporting) {
            return;
        }
        String message = bounded(String.valueOf(status.getMessage()));
        Throwable failure = status.getThrowable();
        if (failure != null) {
            message += " (" + bounded(failure.toString()) + ")";
        }
        if (reported.contains(message)) {
            return;
        }
        if (reported.size() >= MAX_FAILURES) {
            if (limitReported) {
                return;
            }
            limitReported = true;
            message = "Further backend errors are suppressed after " + MAX_FAILURES + " distinct failures";
        } else {
            reported.add(message);
        }
        reporting = true;
        try {
            byte[] bytes = ("[Avrix logging ERROR] " + message + System.lineSeparator()).getBytes(charset);
            if (!write(errorStream, bytes) && !write(fallbackStream, bytes)) {
                writable = false;
            }
        } finally {
            reporting = false;
        }
    }

    private static boolean write(OutputStream stream, byte[] bytes) {
        try {
            stream.write(bytes);
            stream.flush();
            return true;
        } catch (IOException | RuntimeException failure) {
            // A missing console must not recursively generate another backend status.
            return false;
        }
    }

    private static String bounded(String message) {
        int end = Math.min(message.length(), MAX_MESSAGE_LENGTH);
        if (end < message.length() && Character.isHighSurrogate(message.charAt(end - 1))) {
            end--;
        }
        String singleLine = DisplayText.sanitizeSingleLine(message.substring(0, end));
        return end < message.length() ? singleLine + "..." : singleLine;
    }
}
