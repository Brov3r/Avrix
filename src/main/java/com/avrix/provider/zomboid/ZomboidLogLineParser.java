package com.avrix.provider.zomboid;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses Project Zomboid log lines and routes them to appropriate log level consumers.
 * <p>
 * It identifies the log level from the line header or message prefix and strips formatting
 * before passing the clean message to the corresponding sink.
 */
public final class ZomboidLogLineParser implements Consumer<String> {

    /**
     * Matches the level and message in a Zomboid header.
     * Possessive whitespace prevents expensive retries on long non-game whitespace runs.
     */
    private static final Pattern HEADER_PATTERN = Pattern.compile(
            "^[ \t]*+(?<lvl>LOG|INFO|ERROR|WARN|DEBUG|TRACE)\\s*+:?\\s*+(?:\\S++\\s++)?"
                    + "(?:f:\\d++(?:,[^>]*+)?\\s*+)?(?:st:[^>]++\\s*+)?(?:at\\s++\\S+\\s*+)?"
                    + ">[ \t]?(?:\\d+\\s+)?(?<msg>.*)$"
    );

    /**
     * Regex pattern for textual level prefixes emitted by game code and Lua scripts.
     */
    private static final Pattern TEXT_LEVEL_PREFIX = Pattern.compile(
            "^(ERROR|WARNING|WARN|DEBUG|TRACE|INFO)\\s*:\\s*", Pattern.CASE_INSENSITIVE
    );

    /**
     * Regex pattern to normalize spaces around the '>' arrow in log messages.
     * <p>
     * {@code \G} lets the next match start at the end of the previous one, so whitespace consumed after an arrow
     * still allows an immediately following arrow to match, preserving the old semantics without quadratic scans.
     */
    private static final Pattern SPACES_AROUND_ARROW_PATTERN =
            Pattern.compile("(?:\\G|(?<!\\s))\\s++>\\s?");

    private static final Pattern STACK_FRAME_PATTERN =
            Pattern.compile("[\\w.$/]+\\.[\\w$<>]+\\([^)]*\\)|\\.\\.\\. \\d+ more");

    private final Consumer<String> errorSink;
    private final Consumer<String> warnSink;
    private final Consumer<String> infoSink;
    private final Consumer<String> debugSink;
    private final Consumer<String> traceSink;
    private final Consumer<String> fallbackSink;
    private final boolean markStackContinuations;

    /**
     * Creates a new parser with the specified log level sinks.
     *
     * @param errorSink    consumer for ERROR level messages
     * @param warnSink     consumer for WARN level messages
     * @param infoSink     consumer for INFO level messages
     * @param debugSink    consumer for DEBUG level messages
     * @param traceSink    consumer for TRACE level messages
     * @param fallbackSink consumer for unparsed or unrecognized messages
     * @throws NullPointerException if any sink is null
     */
    public ZomboidLogLineParser(Consumer<String> errorSink,
                                Consumer<String> warnSink,
                                Consumer<String> infoSink,
                                Consumer<String> debugSink,
                                Consumer<String> traceSink,
                                Consumer<String> fallbackSink) {
        this(errorSink, warnSink, infoSink, debugSink, traceSink, fallbackSink, false);
    }

    private ZomboidLogLineParser(Consumer<String> errorSink,
                                Consumer<String> warnSink,
                                Consumer<String> infoSink,
                                Consumer<String> debugSink,
                                Consumer<String> traceSink,
                                Consumer<String> fallbackSink,
                                boolean markStackContinuations) {
        this.errorSink = Objects.requireNonNull(errorSink, "errorSink must not be null");
        this.warnSink = Objects.requireNonNull(warnSink, "warnSink must not be null");
        this.infoSink = Objects.requireNonNull(infoSink, "infoSink must not be null");
        this.debugSink = Objects.requireNonNull(debugSink, "debugSink must not be null");
        this.traceSink = Objects.requireNonNull(traceSink, "traceSink must not be null");
        this.fallbackSink = Objects.requireNonNull(fallbackSink, "fallbackSink must not be null");
        this.markStackContinuations = markStackContinuations;
    }

    /**
     * Creates the provider's stack-marking adapter without changing the public legacy parser contract.
     *
     * @param errorSink error output
     * @param warnSink warning output
     * @param infoSink informational output
     * @param debugSink debug output
     * @param traceSink trace output
     * @param fallbackSink unrecognized output
     * @return parser adding only neutral stack continuation markers
     */
    static ZomboidLogLineParser forGameOutput(Consumer<String> errorSink,
                                            Consumer<String> warnSink,
                                            Consumer<String> infoSink,
                                            Consumer<String> debugSink,
                                            Consumer<String> traceSink,
                                            Consumer<String> fallbackSink) {
        return new ZomboidLogLineParser(errorSink, warnSink, infoSink, debugSink, traceSink, fallbackSink, true);
    }

    /**
     * Parses a raw log line and routes it to the appropriate sink.
     *
     * @param rawLine the raw log line to process
     */
    @Override
    public void accept(String rawLine) {
        if (rawLine == null) {
            return;
        }

        String line = rawLine.stripTrailing();
        if (line.isEmpty()) {
            return;
        }

        Parsed parsed = parse(line);
        if (parsed == null) {
            fallbackSink.accept(withStackMarker(line));
            return;
        }

        if (parsed.message().isBlank()) {
            return;
        }

        String message = withStackMarker(parsed.message());
        switch (parsed.level()) {
            case ERROR -> errorSink.accept(message);
            case WARN -> warnSink.accept(message);
            case DEBUG -> debugSink.accept(message);
            case TRACE -> traceSink.accept(message);
            case INFO -> infoSink.accept(message);
            default -> fallbackSink.accept(message);
        }
    }

    private String withStackMarker(String message) {
        if (!markStackContinuations) {
            return message;
        }
        String stripped = message.stripLeading();
        String frame = stripped.startsWith("at ") ? stripped.substring(3) : stripped;
        boolean continuation = stripped.startsWith("Caused by:")
                || stripped.startsWith("Suppressed:") || STACK_FRAME_PATTERN.matcher(frame).matches();
        // Continuations remain immediately visible, including when a process exits between stack frames.
        return continuation ? "[stack] " + message : message;
    }

    /**
     * Extracts the log level and message from a formatted log line.
     *
     * @param line the log line to parse
     * @return a {@link Parsed} record containing the level and message, or {@code null} if unrecognized
     */
    private static Parsed parse(String line) {
        // Most intercepted plugin/tool output has no game header; do not run a header regex on it.
        if (line.indexOf('>') < 0) {
            return null;
        }
        Matcher header = HEADER_PATTERN.matcher(line);
        if (!header.matches()) {
            return null;
        }

        Level level = Level.fromHeader(header.group("lvl"));
        String message = header.group("msg");

        String checkMsg = message.stripLeading();
        if (checkMsg.length() >= 3 && checkMsg.charAt(0) == '[' && checkMsg.charAt(2) == ']') {
            Level prefixLevel = Level.fromPrefix(checkMsg.charAt(1));
            if (prefixLevel != null) {
                level = prefixLevel;
                int closeBracketIdx = checkMsg.indexOf(']');
                message = checkMsg.substring(closeBracketIdx + 1).stripLeading();
                checkMsg = message;
            }
        }

        Matcher textualPrefix = TEXT_LEVEL_PREFIX.matcher(checkMsg);
        if (textualPrefix.find()) {
            level = Level.fromHeader(textualPrefix.group(1));
            message = checkMsg.substring(textualPrefix.end());
        }

        if (message.contains(">")) {
            message = SPACES_AROUND_ARROW_PATTERN.matcher(message).replaceAll(" > ");
        }

        return new Parsed(level, message);
    }

    /**
     * Represents the supported log levels and provides parsing utilities.
     */
    private enum Level {
        /**
         * Error-level messages.
         */
        ERROR,
        /**
         * Warning-level messages.
         */
        WARN,
        /**
         * Informational messages.
         */
        INFO,
        /**
         * Debug messages.
         */
        DEBUG,
        /**
         * Trace messages.
         */
        TRACE;

        /**
         * Resolves a log level from a header token.
         *
         * @param token the header token
         * @return the corresponding log level
         */
        private static Level fromHeader(String token) {
            return switch (token.toUpperCase(Locale.ROOT)) {
                case "ERROR" -> ERROR;
                case "WARN", "WARNING" -> WARN;
                case "DEBUG" -> DEBUG;
                case "TRACE" -> TRACE;
                default -> INFO;
            };
        }

        /**
         * Resolves a log level from a message prefix character.
         *
         * @param prefix the prefix character
         * @return the corresponding log level, or {@code null} if unrecognized
         */
        private static Level fromPrefix(char prefix) {
            return switch (prefix) {
                case '!' -> ERROR;
                case '?' -> WARN;
                case '$' -> DEBUG;
                case '-' -> TRACE;
                case '#' -> INFO;
                default -> null;
            };
        }
    }

    /**
     * Holds the result of parsing a log line.
     *
     * @param level   the detected log level
     * @param message the extracted log message
     */
    private record Parsed(Level level, String message) {
    }
}
