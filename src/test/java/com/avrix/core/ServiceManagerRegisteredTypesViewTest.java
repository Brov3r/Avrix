package com.avrix.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies snapshot iteration while registrations change on another thread.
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
     * Shows that concurrent registration does not invalidate an iteration in progress.
     *
     * @throws InterruptedException if the mutator thread cannot be joined
     */
    @Test
    @DisplayName("Should iterate immutable snapshots during concurrent registration")
    void shouldAllowConcurrentIteration() throws InterruptedException {
        ServiceManager.register(FirstService.class, new FirstServiceImpl());

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch mutated = new CountDownLatch(1);
        Thread mutator = Thread.ofVirtual().name("service-manager-mutator")
                .unstarted(() -> mutateSecondService(running, failure, mutated));

        mutator.start();
        try {
            boolean changed = mutated.await(5, TimeUnit.SECONDS);
            if (failure.get() != null) {
                throw new AssertionError("Concurrent registration failed", failure.get());
            }
            assertThat(changed).as("mutator executed a complete change cycle").isTrue();
            for (int iteration = 0; iteration < ITERATION_BUDGET; iteration++) {
                for (Class<?> serviceType : ServiceManager.getRegisteredTypes()) {
                    assertThat(serviceType).isIn(FirstService.class, SecondService.class);
                }
            }
        } finally {
            running.set(false);
            mutator.interrupt();
            mutator.join(TimeUnit.SECONDS.toMillis(5));
            assertThat(mutator.isAlive()).as("mutator cleanup").isFalse();
        }

        if (failure.get() != null) {
            throw new AssertionError("Concurrent registration failed", failure.get());
        }
    }

    private static void mutateSecondService(
            AtomicBoolean running, AtomicReference<Throwable> failure, CountDownLatch mutated) {
        try {
            boolean registered = false;
            while (running.get()) {
                if (registered) {
                    ServiceManager.unregister(SecondService.class);
                    mutated.countDown();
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
