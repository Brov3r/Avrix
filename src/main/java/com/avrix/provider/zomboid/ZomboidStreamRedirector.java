package com.avrix.provider.zomboid;

import com.avrix.logger.LineReadingOutputStream;
import org.slf4j.Logger;

import java.io.PrintStream;
import java.nio.charset.Charset;
import java.util.function.Consumer;

/** Redirects game output to the provider logger and restores the original process streams. */
final class ZomboidStreamRedirector implements AutoCloseable {
    private final Logger logger;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private PrintStream redirectedOut;
    private PrintStream redirectedErr;

    /**
     * Creates a redirector without changing the process streams.
     *
     * @param logger provider logger that receives game output and redirection diagnostics
     */
    ZomboidStreamRedirector(Logger logger) {
        this.logger = logger;
    }

    boolean isRedirecting() {
        return redirectedOut != null;
    }

    /** Reinstalls the existing streams after game bootstrap without losing the original console or buffered text. */
    void reapply() {
        if (isRedirecting()) {
            System.setOut(redirectedOut);
            System.setErr(redirectedErr);
        }
    }

    /**
     * Captures the current streams and redirects game output until {@link #close()}.
     * Repeated calls leave an active redirection in place.
     *
     * @param providerId provider identifier for failure diagnostics
     * @throws IllegalStateException if redirection fails and the original streams are restored
     */
    void redirect(String providerId) {
        if (redirectedOut != null) {
            return;
        }

        logger.info("Redirecting standard output and error streams to Avrix logging subsystem...");
        PrintStream previousOut = System.out;
        PrintStream previousErr = System.err;
        PrintStream newOut = null;
        PrintStream newErr = null;
        try {
            newOut = createStream(logger::info);
            newErr = createStream(logger::error);
            System.setOut(newOut);
            System.setErr(newErr);
            originalOut = previousOut;
            originalErr = previousErr;
            redirectedOut = newOut;
            redirectedErr = newErr;
        } catch (Exception e) {
            closeAfterFailure(newOut, e);
            closeAfterFailure(newErr, e);
            System.setOut(previousOut);
            System.setErr(previousErr);
            logger.error("Failed to redirect system IO streams", e);
            throw new IllegalStateException("Failed to configure stream redirection for: " + providerId, e);
        }
    }

    private PrintStream createStream(Consumer<String> defaultSink) {
        Charset charset = Charset.defaultCharset();
        ZomboidLogLineParser parser = ZomboidLogLineParser.forGameOutput(
                logger::error, logger::warn, defaultSink, logger::debug, logger::trace, defaultSink);
        return new PrintStream(new LineReadingOutputStream(parser, charset, false), true, charset);
    }

    /** Flushes pending output and restores the streams captured before redirection. */
    @Override
    public void close() {
        if (redirectedOut == null) {
            return;
        }
        redirectedOut.flush();
        redirectedOut.close();
        redirectedErr.flush();
        redirectedErr.close();
        System.setOut(originalOut);
        System.setErr(originalErr);
        originalOut.flush();
        originalErr.flush();
        redirectedOut = null;
        redirectedErr = null;
        originalOut = null;
        originalErr = null;
    }

    private static void closeAfterFailure(PrintStream stream, Exception failure) {
        if (stream != null) {
            try {
                stream.close();
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
            }
        }
    }
}
