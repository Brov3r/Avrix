package com.avrix.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies explicit TRACE opt-in without lowering the file threshold or default root verbosity.
 */
class LogbackExplicitTraceTest {

    @TempDir
    private Path directory;

    @Test
    void shouldDeliverExplicitTraceToConsoleButNotToFile() throws Exception {
        var context = configure("TRACE");
        var console = (IsolatedConsoleAppender) context.getLogger("ROOT").getAppender("ISOLATED_CONSOLE");
        var output = new ByteArrayOutputStream();
        Field field = IsolatedConsoleAppender.class.getDeclaredField("outStream");
        field.setAccessible(true);
        field.set(console, output);
        try {
            var logger = context.getLogger("trace-probe");
            assertThat(context.getLogger("ROOT").getLevel()).isEqualTo(Level.TRACE);
            assertThat(logger.isTraceEnabled()).isTrue();
            logger.trace("TRACE_SENTINEL");
            logger.debug("DEBUG_SENTINEL");
        } finally {
            context.stop();
        }
        assertThat(output.toString()).contains("TRACE_SENTINEL", "DEBUG_SENTINEL");
        assertThat(logText()).contains("DEBUG_SENTINEL").doesNotContain("TRACE_SENTINEL");
    }

    @Test
    void shouldKeepDebugFileLoggingWhenConsoleIsRestricted() throws Exception {
        var context = configure("ERROR");
        try {
            assertThat(context.getLogger("ROOT").getLevel()).isEqualTo(Level.DEBUG);
            context.getLogger("debug-probe").debug("DEBUG_FILE_SENTINEL");
        } finally {
            context.stop();
        }
        assertThat(logText()).contains("DEBUG_FILE_SENTINEL");
    }

    @Test
    void shouldExposeAnInvalidFileTargetAsABackendError() throws Exception {
        Path blocker = Files.writeString(directory.resolve("blocker"), "not a directory");
        var context = new LoggerContext();
        context.putProperty("avrix.log.dir", blocker.resolve("logs").toString());
        context.putProperty("console.level", "ERROR");
        try {
            configure(context);
            assertThat(context.getLogger("ROOT").getAppender("FILE").isStarted()).isFalse();
            assertThat(context.getStatusManager().getCopyOfStatusListenerList())
                    .anyMatch(BackendStatusListener.class::isInstance);
            assertThat(context.getStatusManager().getCopyOfStatusList())
                    .anyMatch(status -> status.getLevel() == Status.ERROR);
        } finally {
            context.stop();
        }
    }

    private LoggerContext configure(String consoleLevel) throws Exception {
        var context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        context.putProperty("avrix.log.dir", directory.toString());
        context.putProperty("console.level", consoleLevel);
        configure(context);
        return context;
    }

    private void configure(LoggerContext context) throws Exception {
        var configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(getClass().getResource("/logback.xml"));
    }

    private String logText() throws Exception {
        try (var files = Files.list(directory)) {
            StringBuilder result = new StringBuilder();
            for (Path path : files.filter(path -> path.toString().endsWith(".log")).toList()) {
                result.append(Files.readString(path));
            }
            return result.toString();
        }
    }
}
