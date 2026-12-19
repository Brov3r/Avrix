package com.avrix.mixin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.LoggerAdapterAbstract;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mixin logger adapter that forwards messages to SLF4J.
 */
final class Slf4jMixinLogger extends LoggerAdapterAbstract {

    private static final StackWalker STACK_WALKER = StackWalker.getInstance();
    private static final String HOST_CONFIG_PREFIX = "mixins/host/";

    /**
     * Scoped context carrying the first strict-mode validation failure swallowed during a transformation.
     */
    static final ScopedValue<StrictFailure> STRICT_FAILURE = ScopedValue.newInstance();

    private final Logger logger;

    /**
     * Creates a logger adapter.
     *
     * @param name Mixin logger name
     * @throws NullPointerException if {@code name} is null
     */
    Slf4jMixinLogger(String name) {
        super(Objects.requireNonNull(name, "Logger name cannot be null"));
        this.logger = LoggerFactory.getLogger(name.startsWith("mixin") ? name : "mixin." + name);
    }

    /**
     * Returns the backend logger type.
     *
     * @return adapter type
     */
    @Override
    public String getType() {
        return "SLF4J";
    }

    /**
     * Logs a caught exception.
     *
     * @param level     severity level
     * @param throwable caught exception
     */
    @Override
    public void catching(Level level, Throwable throwable) {
        log(level, "Caught exception", throwable);
    }

    /**
     * Logs a formatted message.
     *
     * @param level   severity level
     * @param message message template
     * @param params  template parameters
     */
    @Override
    public void log(Level level, String message, Object... params) {
        switch (level) {
            case FATAL, ERROR -> logger.error(message, params);
            case WARN -> logger.warn(message, params);
            case INFO -> logger.info(message, params);
            case DEBUG -> logger.debug(message, params);
            case TRACE -> logger.trace(message, params);
            default -> logger.debug(message, params);
        }
    }

    /**
     * Logs a message with an exception.
     *
     * @param level     severity level
     * @param message   message template
     * @param throwable exception to log
     */
    @Override
    public void log(Level level, String message, Throwable throwable) {
        switch (level) {
            case FATAL, ERROR -> logger.error(message, throwable);
            case WARN -> logger.warn(message, throwable);
            case INFO -> logger.info(message, throwable);
            case DEBUG -> logger.debug(message, throwable);
            case TRACE -> logger.trace(message, throwable);
            default -> logger.debug(message, throwable);
        }
        captureStrictFailure(level, throwable);
    }

    /**
     * Captures an invalid-mixin error that {@code MixinConfig.postInitialise} logs and swallows for a required
     * Avrix configuration during a strict transformation.
     *
     * @param level     severity level of the logged message
     * @param throwable logged throwable, or {@code null}
     */
    private static void captureStrictFailure(Level level, Throwable throwable) {
        if ((level != Level.ERROR && level != Level.FATAL)
                || !STRICT_FAILURE.isBound()
                || !(throwable instanceof InvalidMixinException invalidMixin)) {
            return;
        }

        IMixinInfo mixin = invalidMixin.getMixin();
        if (mixin == null) {
            return;
        }
        IMixinConfig config = mixin.getConfig();
        if (config == null || !config.isRequired()) {
            return;
        }
        String configName = config.getName();
        if (configName == null || !configName.startsWith(HOST_CONFIG_PREFIX)) {
            return;
        }

        boolean swallowedByPostInitialise = STACK_WALKER.walk(frames -> frames.anyMatch(frame ->
                "org.spongepowered.asm.mixin.transformer.MixinConfig".equals(frame.getClassName())
                        && "postInitialise".equals(frame.getMethodName())));
        if (swallowedByPostInitialise) {
            STRICT_FAILURE.get().capture(invalidMixin);
        }
    }

    /**
     * Logs and returns a throwable that is about to be thrown.
     *
     * @param throwable throwable about to be thrown
     * @param <T>       throwable type
     * @return the supplied throwable
     */
    @Override
    public <T extends Throwable> T throwing(T throwable) {
        log(Level.ERROR, "Throwing exception", throwable);
        return throwable;
    }

    /**
     * Holds swallowed strict-mode validation failures for one transformation call.
     */
    static final class StrictFailure {
        private List<InvalidMixinException> failures;

        /**
         * Returns the first captured validation failure, if any.
         *
         * @return first validation failure, or {@code null} when none was captured
         */
        InvalidMixinException first() {
            return failures == null ? null : failures.getFirst();
        }

        /**
         * Returns all validation failures captured during the transformation.
         *
         * @return captured validation failures in logging order, or an empty list when none were captured
         */
        List<InvalidMixinException> failures() {
            return failures == null ? List.of() : failures;
        }

        /**
         * Adds a swallowed validation failure, allocating the collector only on the first error.
         *
         * @param failure swallowed validation failure
         */
        private void capture(InvalidMixinException failure) {
            if (failures == null) {
                failures = new ArrayList<>();
            }
            failures.add(failure);
        }
    }
}
