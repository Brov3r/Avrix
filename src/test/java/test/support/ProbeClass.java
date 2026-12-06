package test.support;

/**
 * Minimal class used as a classpath fixture for loader verification.
 */
public final class ProbeClass {

    private ProbeClass() {
    }

    /**
     * Returns a marker value.
     *
     * @return marker string
     */
    public static String mark() {
        return "probe";
    }
}
