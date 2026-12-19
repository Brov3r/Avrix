package test.loader;

/**
 * Test provider whose construction fails with a configurable fatal JVM error.
 * <p>
 * {@link java.util.ServiceLoader} wraps constructor failures in
 * {@link java.util.ServiceConfigurationError}, which lets tests verify that fatal causes are rethrown instead of
 * being converted into recoverable discovery errors.
 */
public final class FatalGameProvider extends TestGameProvider {

    /**
     * Fatal error thrown by the next constructor invocation, or {@code null} to construct normally.
     */
    private static volatile VirtualMachineError failure;

    /**
     * Configures the fatal error thrown by the next constructor invocation.
     *
     * @param failure fatal error to throw, or {@code null} to construct normally
     */
    public static void setFailure(VirtualMachineError failure) {
        FatalGameProvider.failure = failure;
    }

    /**
     * Constructs a provider instance or throws the configured fatal error.
     *
     * @throws VirtualMachineError the configured fatal error, when set
     */
    public FatalGameProvider() {
        VirtualMachineError configuredFailure = failure;
        if (configuredFailure != null) {
            throw configuredFailure;
        }
    }
}
