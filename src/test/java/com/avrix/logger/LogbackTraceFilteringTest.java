package com.avrix.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.filter.ThresholdFilter;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the effective log levels of the shipped logback configuration.
 */
class LogbackTraceFilteringTest {

    /**
     * Verifies that the root logger uses the highest level accepted by the shipped appenders.
     *
     * @param tempDir temporary directory used as the log directory
     * @throws Exception if the configuration cannot be loaded
     */
    @Test
    void shouldUseHighestConfiguredAppenderLevel(@TempDir Path tempDir) throws Exception {
        URL config = Objects.requireNonNull(getClass().getResource("/logback.xml"), "logback.xml not found");
        String previousLogDir = System.getProperty("avrix.log.dir");
        System.setProperty("avrix.log.dir", tempDir.toString().replace('\\', '/'));

        LoggerContext context = new LoggerContext();
        context.setName("logback-trace-verification");
        context.putProperty("avrix.log.dir", tempDir.toString().replace('\\', '/'));
        try {
            JoranConfigurator configurator = new JoranConfigurator();
            configurator.setContext(context);
            configurator.doConfigure(config);

            Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
            assertThat(root.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(threshold(root.getAppender("ISOLATED_CONSOLE"))).isEqualTo(Level.INFO);
            assertThat(threshold(root.getAppender("FILE"))).isEqualTo(Level.DEBUG);

            CountingAppender counting = new CountingAppender();
            counting.setContext(context);
            counting.start();
            root.addAppender(counting);
            try {
                Logger logger = context.getLogger(getClass().getName());
                assertThat(logger.isTraceEnabled()).isFalse();

                logger.trace("trace event that must not be created when no appender accepts it");

                assertThat(counting.count()).isZero();
                assertThat(logFilesAreEmpty(tempDir)).isTrue();
            } finally {
                root.detachAppender(counting);
                counting.stop();
            }
        } finally {
            context.stop();
            if (previousLogDir == null) {
                System.clearProperty("avrix.log.dir");
            } else {
                System.setProperty("avrix.log.dir", previousLogDir);
            }
        }
    }

    private static Level threshold(Appender<ILoggingEvent> appender) {
        assertThat(appender).isNotNull();
        return appender.getCopyOfAttachedFiltersList().stream()
                .filter(ThresholdFilter.class::isInstance)
                .map(ThresholdFilter.class::cast)
                .map(LogbackTraceFilteringTest::levelOf)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No threshold filter configured"));
    }

    private static Level levelOf(ThresholdFilter filter) {
        try {
            Field field = ThresholdFilter.class.getDeclaredField("level");
            field.setAccessible(true);
            return (Level) field.get(filter);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Unable to read threshold filter level", e);
        }
    }

    private static boolean logFilesAreEmpty(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).allMatch(LogbackTraceFilteringTest::isEmpty);
        }
    }

    private static boolean isEmpty(Path path) {
        try {
            return Files.size(path) == 0L;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Appender that counts delivered events without producing output.
     */
    private static final class CountingAppender extends AppenderBase<ILoggingEvent> {
        private final AtomicInteger count = new AtomicInteger();

        /**
         * Counts an event delivered to this appender.
         *
         * @param event delivered logging event
         */
        @Override
        protected void append(ILoggingEvent event) {
            count.incrementAndGet();
        }

        private int count() {
            return count.get();
        }
    }
}
