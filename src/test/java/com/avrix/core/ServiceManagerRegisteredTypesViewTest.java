package com.avrix.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies whether {@link ServiceManager#getRegisteredTypes()} exposes a live view or a snapshot.
 */
@DisplayName("ServiceManager registered-types view")
class ServiceManagerRegisteredTypesViewTest {

    private static final int ITERATION_BUDGET = 50_000;

    /**
     * Clears the shared registry before each test.
     */
    @BeforeEach
    void setUp() {
        ServiceManager.clear();
    }

    /**
     * Clears the shared registry after each test.
     */
    @AfterEach
    void tearDown() {
        ServiceManager.clear();
    }

    /**
     * Shows that the returned set is a snapshot taken when it was requested.
     */
    @Test
    @DisplayName("Should return a snapshot of registrations")
    void shouldReturnSnapshotOfRegistrations() {
        ServiceManager.register(FirstService.class, new FirstServiceImpl());

        Set<Class<?>> registeredTypes = ServiceManager.getRegisteredTypes();
        assertThat(registeredTypes).containsExactly(FirstService.class);

        ServiceManager.register(SecondService.class, new SecondServiceImpl());

        assertThat(registeredTypes).doesNotContain(SecondService.class);
        assertThat(ServiceManager.getRegisteredTypes())
                .containsExactlyInAnyOrder(FirstService.class, SecondService.class);
    }

    /**
     * Shows that the returned view is read-only even though it is live.
     */
    @Test
    @DisplayName("Should reject modification through the returned set")
    void shouldRejectExternalModification() {
        ServiceManager.register(FirstService.class, new FirstServiceImpl());

        Set<Class<?>> registeredTypes = ServiceManager.getRegisteredTypes();

        assertThatThrownBy(() -> registeredTypes.add(SecondService.class))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    /**
     * Shows that concurrent registration does not invalidate an iteration in progress.
     *
     * @throws InterruptedException if the mutator thread cannot be joined
     */
    @Test
    @DisplayName("Should allow weakly consistent iteration during concurrent registration")
    void shouldAllowConcurrentIteration() throws InterruptedException {
        ServiceManager.register(FirstService.class, new FirstServiceImpl());

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread mutator = new Thread(() -> mutateSecondService(running, failure), "service-manager-mutator");

        mutator.start();
        try {
            for (int iteration = 0; iteration < ITERATION_BUDGET; iteration++) {
                for (Class<?> serviceType : ServiceManager.getRegisteredTypes()) {
                    if (serviceType == null) {
                        throw new IllegalStateException("Iterated a null service type");
                    }
                }
            }
        } catch (Throwable throwable) {
            failure.set(throwable);
        } finally {
            running.set(false);
            mutator.join();
        }

        assertThat(failure.get()).isNull();
    }

    private static void mutateSecondService(AtomicBoolean running, AtomicReference<Throwable> failure) {
        try {
            boolean registered = false;
            while (running.get()) {
                if (registered) {
                    ServiceManager.unregister(SecondService.class);
                } else {
                    ServiceManager.register(SecondService.class, new SecondServiceImpl());
                }
                registered = !registered;
            }
        } catch (Throwable throwable) {
            failure.set(throwable);
        }
    }

    interface FirstService {
    }

    static final class FirstServiceImpl implements FirstService {
    }

    interface SecondService {
    }

    static final class SecondServiceImpl implements SecondService {
    }
}
