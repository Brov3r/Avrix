package com.avrix.provider.zomboid;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies default-charset game producers independently of a legacy console encoding. */
class ZomboidGameProviderEncodingRegressionTest {
    @TempDir
    private Path directory;

    @Test
    void shouldPreserveUtf8GameAndDirectPrintOutputWithCp1251OriginalStreams() throws Exception {
        PrintStream hostOut = System.out;
        PrintStream hostErr = System.err;
        Charset consoleCharset = Charset.forName("windows-1251");
        ByteArrayOutputStream consoleBytes = new ByteArrayOutputStream();
        PrintStream consoleOut = new PrintStream(consoleBytes, true, consoleCharset);
        PrintStream consoleErr = new PrintStream(new ByteArrayOutputStream(), true, consoleCharset);
        Logger logger = (Logger) LoggerFactory.getLogger(ZomboidGameProvider.class);
        LoggerContext context = logger.getLoggerContext();
        Level previousLevel = logger.getLevel();
        boolean previousAdditive = logger.isAdditive();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.setContext(context);
        events.start();
        PatternLayoutEncoder encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setPattern("%msg%n");
        encoder.start();
        Path file = directory.resolve("redirected.log");
        FileAppender<ILoggingEvent> fileAppender = new FileAppender<>();
        fileAppender.setContext(context);
        fileAppender.setFile(file.toString());
        fileAppender.setEncoder(encoder);
        fileAppender.start();
        OriginalStreamAppender consoleAppender = new OriginalStreamAppender(consoleOut);
        consoleAppender.setContext(context);
        consoleAppender.start();
        ZomboidGameProvider provider = new ZomboidGameProvider();
        List<String> expected = List.of("Could not find icon: Build_AnvilStone, script = Каменная наковальня",
                "Прямой stdout",
                "Игровой stderr", "Прямой stderr", "Разделённый UTF-8", "Хвост без перевода");
        try {
            logger.setLevel(Level.INFO);
            logger.setAdditive(false);
            System.setOut(consoleOut);
            System.setErr(consoleErr);
            provider.redirectSystemStreamsToLogger();
            PrintStream redirectedOut = System.out;
            PrintStream redirectedErr = System.err;
            provider.redirectSystemStreamsToLogger();
            assertThat(System.out).isSameAs(redirectedOut);
            assertThat(System.err).isSameAs(redirectedErr);
            assertThat(redirectedOut.charset()).isEqualTo(Charset.defaultCharset());
            assertThat(redirectedErr.charset()).isEqualTo(Charset.defaultCharset());
            logger.addAppender(events);
            logger.addAppender(fileAppender);
            logger.addAppender(consoleAppender);

            // These wrappers model a producer that does not inherit the original console's charset.
            PrintStream gameOut = new PrintStream(redirectedOut, true);
            PrintStream gameErr = new PrintStream(redirectedErr, true);
            gameOut.println("WARN : XuiSkin$EntityUiStyle.Load > " + expected.get(0));
            redirectedOut.println(expected.get(1));
            gameErr.println("LOG : Script f:1234 at VehicleScript.Loaded > " + expected.get(2));
            redirectedErr.println(expected.get(3));
            String splitHeader = "LOG : General f:0 > ";
            byte[] splitLine = (splitHeader + expected.get(4) + "\n").getBytes(Charset.defaultCharset());
            int splitAt = splitHeader.getBytes(Charset.defaultCharset()).length + 1;
            assertThat(splitLine[splitAt - 1]).isEqualTo((byte) 0xD0);
            assertThat(splitLine[splitAt]).isEqualTo((byte) 0xA0);
            redirectedOut.write(splitLine, 0, splitAt);
            redirectedOut.flush();
            assertThat(events.list).hasSize(4);
            redirectedOut.write(splitLine, splitAt, splitLine.length - splitAt);
            redirectedOut.print(expected.get(5));
            provider.close();

            assertThat(System.out).isSameAs(consoleOut);
            assertThat(System.err).isSameAs(consoleErr);
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactlyElementsOf(expected);
            assertThat(events.list).extracting(ILoggingEvent::getLevel)
                    .containsExactly(Level.WARN, Level.INFO, Level.ERROR, Level.ERROR, Level.INFO, Level.INFO);
            assertThat(Files.readAllLines(file, StandardCharsets.UTF_8)).containsExactlyElementsOf(expected);
            assertThat(consoleBytes.toString(consoleCharset).lines().toList()).containsExactlyElementsOf(expected);
        } finally {
            provider.close();
            System.setOut(hostOut);
            System.setErr(hostErr);
            logger.detachAppender(events);
            logger.detachAppender(fileAppender);
            logger.detachAppender(consoleAppender);
            logger.setLevel(previousLevel);
            logger.setAdditive(previousAdditive);
            events.stop();
            fileAppender.stop();
            encoder.stop();
            consoleAppender.stop();
            consoleOut.close();
            consoleErr.close();
        }
    }

    private static final class OriginalStreamAppender extends AppenderBase<ILoggingEvent> {
        private final PrintStream output;

        private OriginalStreamAppender(PrintStream output) {
            this.output = output;
        }

        /**
         * Writes to the captured terminal stream, never to the redirected process stream.
         *
         * @param event decoded message forwarded by the provider
         */
        @Override
        protected void append(ILoggingEvent event) {
            output.println(event.getFormattedMessage());
        }
    }
}
