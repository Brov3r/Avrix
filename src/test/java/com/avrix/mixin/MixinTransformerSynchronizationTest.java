package com.avrix.mixin;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoadingTestProcesses;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.Mixins;
import test.game.StringTargetService;
import test.game.TargetGameService;
import test.mixin.game.RegistrationOnlyMixin;
import test.mixin.game.StrictConfigMixin;
import test.mixin.game.StringTargetMixin;
import test.mixin.game.TargetGameServiceMixin;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies exclusion, unrelated-class progress, registration results, and worker error propagation.
 */
class MixinTransformerSynchronizationTest {
    @Test
    void shouldProtectEligibleWorkWithoutBlockingUnrelatedClasses(@TempDir Path directory) throws Exception {
        LoadingTestProcesses.runJava(directory, SynchronizationProbe.class, List.of());
    }

    /**
     * Keeps process-wide Mixin state out of the test worker while exercising real transformations.
     */
    public static final class SynchronizationProbe {
        private SynchronizationProbe() {
        }

        /**
         * Runs contending registrations and a gated transformation against the real Mixin backend.
         *
         * @param args unused probe arguments
         * @throws Exception if a worker fails, times out, or produces incorrect runtime behavior
         */
        public static void main(String[] args) throws Exception {
            URL classes = TargetGameService.class.getProtectionDomain().getCodeSource().getLocation();
            try (KnotClassLoader loader = new KnotClassLoader(
                    new URL[]{classes}, SynchronizationProbe.class.getClassLoader())) {
                MixinTransformer transformer = new MixinTransformer(loader, true);
                loader.setClassTransformer(transformer);
                loader.setStrictTransformationFailures(true);
                transformer.addMixin(TargetGameServiceMixin.class.getName());
                int configurations = Mixins.getConfigs().size();
                List<Worker> workers = new ArrayList<>();
                try {
                    synchronized (transformer) {
                        workers.add(start("single-registration", () -> {
                            transformer.addMixin(RegistrationOnlyMixin.class.getName());
                            return null;
                        }));
                        workers.add(start("owned-registration", () -> {
                            transformer.addMixin(RegistrationOnlyMixin.class.getName(), "synchronization-fixture");
                            return null;
                        }));
                        workers.add(start("validation", () -> {
                            transformer.validateMixins(List.of(StrictConfigMixin.class.getName()));
                            return null;
                        }));
                        workers.add(start("batch-registration", () -> {
                            transformer.addMixins(List.of(StringTargetMixin.class.getName(),
                                    StringTargetMixin.class.getName()));
                            return null;
                        }));
                        for (Worker worker : workers) {
                            assertBlockedByCurrentThread(worker, transformer);
                        }
                        Worker unrelated = start("unrelated-transform",
                                () -> transformer.transform("loading.unrelated.Probe", new byte[]{1}));
                        workers.add(unrelated);
                        assertThat(unrelated.result().get(5, TimeUnit.SECONDS)).isNull();
                    }
                    for (Worker worker : workers) {
                        worker.result().get(5, TimeUnit.SECONDS);
                    }
                    Worker failing = start("failing-worker", () -> {
                        throw new IllegalStateException("worker failure control");
                    });
                    workers.add(failing);
                    assertThatThrownBy(() -> failing.result().get(5, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(IllegalStateException.class)
                            .hasRootCauseMessage("worker failure control");
                    assertThat(transformer.isMixinRegistered(RegistrationOnlyMixin.class.getName())).isTrue();
                    assertThat(transformer.isMixinRegistered(StringTargetMixin.class.getName())).isTrue();
                    assertThat(transformer.isMixinRegistered(StrictConfigMixin.class.getName())).isFalse();
                    assertThat(Mixins.getConfigs()).hasSize(configurations + 2);

                    Worker target;
                    synchronized (transformer) {
                        target = start("eligible-transform",
                                () -> loader.loadClass(TargetGameService.class.getName()));
                        workers.add(target);
                        assertBlockedByCurrentThread(target, transformer);
                    }
                    Class<?> transformed = (Class<?>) target.result().get(5, TimeUnit.SECONDS);
                    assertThat(transformed.getClassLoader()).isSameAs(loader);
                    assertThat(transformed.getMethod("getGreeting", String.class)
                            .invoke(transformed.getDeclaredConstructor().newInstance(), "World"))
                            .isEqualTo("Intercepted by Avrix Mixin: World");
                    Class<?> stringTarget = loader.loadClass(StringTargetService.class.getName());
                    assertThat(stringTarget.getMethod("getValue")
                            .invoke(stringTarget.getDeclaredConstructor().newInstance())).isEqualTo("string-target");
                } finally {
                    for (Worker worker : workers) {
                        worker.thread().interrupt();
                    }
                    for (Worker worker : workers) {
                        worker.thread().join(TimeUnit.SECONDS.toMillis(5));
                        assertThat(worker.thread().isAlive()).as("worker cleanup: %s", worker.thread().getName())
                                .isFalse();
                    }
                }
            }
        }

        private static Worker start(String name, Callable<Object> operation) {
            CountDownLatch started = new CountDownLatch(1);
            FutureTask<Object> result = new FutureTask<>(() -> {
                started.countDown();
                return operation.call();
            });
            // Platform threads are intentional: ThreadMXBean does not expose virtual-thread monitor ownership.
            Thread thread = Thread.ofPlatform().daemon().name(name).unstarted(result);
            thread.start();
            return new Worker(thread, result, started);
        }

        private static void assertBlockedByCurrentThread(Worker worker, Object monitor) throws Exception {
            assertThat(worker.started().await(5, TimeUnit.SECONDS)).as("worker started").isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                if (worker.result().isDone()) {
                    worker.result().get(5, TimeUnit.SECONDS);
                    throw new AssertionError("Operation bypassed exclusion: " + worker.thread().getName());
                }
                ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(worker.thread().threadId());
                if (info != null && info.getThreadState() == Thread.State.BLOCKED
                        && info.getLockOwnerId() == Thread.currentThread().threadId()
                        && info.getLockInfo() != null
                        && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)) {
                    return;
                }
                Thread.sleep(1);
            }
            throw new AssertionError("Worker never reached the protected operation: " + worker.thread().getName());
        }
    }

    private record Worker(Thread thread, FutureTask<Object> result, CountDownLatch started) {
    }
}
