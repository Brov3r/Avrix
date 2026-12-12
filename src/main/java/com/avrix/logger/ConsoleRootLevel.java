package com.avrix.logger;

import ch.qos.logback.core.PropertyDefinerBase;

/**
 * Keeps the root at DEBUG unless the console explicitly accepts TRACE events.
 */
public final class ConsoleRootLevel extends PropertyDefinerBase {

    private String consoleLevel;

    /**
     * Creates a root-level property definer for Logback configuration.
     */
    public ConsoleRootLevel() {
    }

    /**
     * Sets the resolved console threshold from the Logback configuration.
     *
     * @param consoleLevel configured console threshold
     */
    public void setConsoleLevel(String consoleLevel) {
        this.consoleLevel = consoleLevel;
    }

    /**
     * Returns TRACE for an explicitly trace-enabled console and DEBUG otherwise.
     *
     * @return root threshold preserving DEBUG file logging
     */
    @Override
    public String getPropertyValue() {
        String threshold = consoleLevel == null ? "" : consoleLevel.strip();
        return "TRACE".equalsIgnoreCase(threshold) || "ALL".equalsIgnoreCase(threshold) ? "TRACE" : "DEBUG";
    }
}
