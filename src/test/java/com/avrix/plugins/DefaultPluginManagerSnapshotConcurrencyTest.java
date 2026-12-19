package com.avrix.plugins;

import com.avrix.api.PluginApprovalGate;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.provider.DefaultLoaderProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import test.loader.TestGameProvider;
import test.support.AvrixTestFixtures;

import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static com.avrix.plugins.PluginManagerRegressionFixtures.executor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies atomic report snapshots and reverse lifecycle order without holding collection locks on callbacks.
 */
class DefaultPluginManagerSnapshotConcurrencyTest {
    private static Consumer<PluginData> initializationProbe = data -> {};
    private static Consumer<String> shutdownProbe = id -> {};

    @TempDir
    private Path root;

    @Test
    void shouldPublishStableReportPrefixesDuringConcurrentDirectLoads() throws Exception {
        int count = 24;
        try (var state = session(root, false); var executor = executor(5)) {
            List<PluginData> containers = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                String id = "parallel-" + index;
                Path archive = jar(root.resolve(id + ".jar"), id, "1.0.0", "", Map.of());
                containers.add(new PluginData(archive, null, null, metadata(id, "1.0.0").build()));
            }
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch observed = new CountDownLatch(1);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicReference<List<PluginLoadResult>> retained = new AtomicReference<>();
            Future<?> reader = executor.submit(() -> {
                start.await();
                List<PluginLoadResult> previous = List.of();
                while (!stop.get()) {
                    List<PluginLoadResult> current = state.manager().getLoadResults();
                    assertThat(current).hasSizeGreaterThanOrEqualTo(previous.size());
                    assertThat(current.subList(0, previous.size())).containsExactlyElementsOf(previous);
                    if (!current.isEmpty() && current.size() < count) {
                        retained.compareAndSet(null, current);
                        observed.countDown();
                    }
                    previous = current;
                    Thread.onSpinWait();
                }
                return null;
            });
            List<Future<?>> writers = new ArrayList<>();
            for (PluginData container : containers) {
                writers.add(executor.submit(() -> {
                    start.await();
                    if (container == containers.getLast()) {
                        assertThat(observed.await(10, TimeUnit.SECONDS)).isTrue();
                    }
                    state.manager().loadPlugin(container);
                    return null;
                }));
            }
            try {
                start.countDown();
                for (Future<?> writer : writers) {
                    writer.get(10, TimeUnit.SECONDS);
                }
                assertThat(observed.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                stop.set(true);
                start.countDown();
            }
            reader.get(10, TimeUnit.SECONDS);
            List<PluginLoadResult> results = state.manager().getLoadResults();
            List<PluginLoadResult> earlier = retained.get();
            assertThat(earlier).isNotEmpty().hasSizeLessThan(count);
            assertThat(results).hasSize(count);
            assertThat(results).extracting(PluginLoadResult::pluginId).doesNotHaveDuplicates();
            assertThat(results).allSatisfy(result -> assertThat(result.status()).isEqualTo(PluginLoadStatus.LOADED));
            assertThat(results.subList(0, earlier.size())).containsExactlyElementsOf(earlier);
            assertThatThrownBy(() -> earlier.add(PluginLoadResult.loaded("unexpected")))
                    .isInstanceOf(UnsupportedOperationException.class);
            state.manager().close();
            assertThat(state.manager().getLoadResults()).containsExactlyElementsOf(results);
        }
    }

    @Test
    void shouldKeepSnapshotsStableAndRejectDirectLoadsDuringBatchApproval() throws Exception {
        CountDownLatch approvalEntered = new CountDownLatch(1);
        CountDownLatch releaseApproval = new CountDownLatch(1);
        PluginApprovalGate gate = (archive, metadata) -> {
            approvalEntered.countDown();
            try {
                if (!releaseApproval.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Approval was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Approval interrupted", exception);
            }
            return PluginApprovalGate.Status.APPROVED;
        };
        Path directory = root.resolve("plugins");
        LoaderConfig config = LoaderConfig.defaults().withPluginsDirectory(directory).withEnvironment(Environment.BOTH);
        try (var loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
                var executor = executor(3)) {
            var manager = new DefaultPluginManager(config, loader, new TestGameProvider(), new DefaultLoaderProvider(),
                    name -> {}, new PluginScanner(config), new PluginManifestParser(), gate);
            manager.init();
            try {
                Path before = jar(root.resolve("before.jar"), "before", "1.0.0", "", Map.of());
                manager.loadPlugin(new PluginData(before, null, null, metadata("before", "1.0.0").build()));
                List<PluginLoadResult> previous = manager.getLoadResults();
                jar(directory.resolve("discovered.jar"), "discovered", "1.0.0", "", Map.of());
                Future<?> batch = executor.submit(manager::loadPlugins);
                assertThat(approvalEntered.await(10, TimeUnit.SECONDS)).isTrue();

                List<PluginLoadResult> empty = executor.submit(manager::getLoadResults).get(5, TimeUnit.SECONDS);
                assertThat(empty).isEmpty();
                Path during = jar(root.resolve("during.jar"), "during", "1.0.0", "", Map.of());
                PluginData direct = new PluginData(during, null, null, metadata("during", "1.0.0").build());
                Future<?> attempt = executor.submit(() -> manager.loadPlugin(direct));
                assertThatThrownBy(() -> attempt.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOf(IllegalStateException.class).hasMessageContaining("batch preparation");
                List<PluginLoadResult> concurrent = manager.getLoadResults();
                assertThat(concurrent).extracting(PluginLoadResult::pluginId).containsExactly("during");
                assertThat(concurrent.getFirst().status()).isEqualTo(PluginLoadStatus.FAILED);

                releaseApproval.countDown();
                batch.get(10, TimeUnit.SECONDS);
                manager.loadPlugin(direct);
                assertThat(manager.isLoaded("during")).isTrue();

                assertThat(previous).extracting(PluginLoadResult::pluginId).containsExactly("before");
                assertThat(empty).isEmpty();
                assertThat(concurrent).extracting(PluginLoadResult::pluginId).containsExactly("during");
                assertThat(manager.getLoadResults()).extracting(PluginLoadResult::pluginId)
                        .startsWith("during").contains("before", "discovered");
            } finally {
                releaseApproval.countDown();
                manager.close();
            }
        }
    }

    @Test
    void shouldKeepCallbacksOutsideSnapshotLocksAndReverseSuccessfulLoadOrderOnClose() throws Exception {
        List<String> events = new ArrayList<>();
        AtomicReference<Throwable> observationFailure = new AtomicReference<>();
        AtomicInteger completedReads = new AtomicInteger();
        try (var state = session(root, false); var reader = executor(1)) {
            initializationProbe = data -> {
                events.add("init:" + data.id());
                readFromAnotherThread(state.manager(), reader, observationFailure, completedReads);
            };
            shutdownProbe = id -> {
                events.add("shutdown:" + id);
                readFromAnotherThread(state.manager(), reader, observationFailure, completedReads);
            };
            try {
                for (String id : List.of("first", "second")) {
                    String entrypoint = SnapshotProbe.class.getName();
                    Path archive = jar(root.resolve(id + ".jar"), id, "1.0.0", "",
                            Map.of(entrypoint.replace('.', '/') + ".class",
                                    AvrixTestFixtures.classBytes(SnapshotProbe.class)));
                    state.manager().loadPlugin(new PluginData(archive, null, null,
                            metadata(id, "1.0.0").entrypoint(entrypoint).build()));
                }

                state.manager().close();

                assertThat(observationFailure.get()).as("callback snapshot observations").isNull();
                assertThat(completedReads).hasValue(4);
                assertThat(events).containsExactly("init:first", "init:second", "shutdown:second", "shutdown:first");
                assertThat(state.manager().getLoadResults()).extracting(PluginLoadResult::pluginId)
                        .containsExactly("first", "second");
            } finally {
                state.manager().close();
                initializationProbe = data -> {};
                shutdownProbe = id -> {};
            }
        }
    }

    private static void readFromAnotherThread(DefaultPluginManager manager, ExecutorService executor,
                                             AtomicReference<Throwable> failure, AtomicInteger completed) {
        try {
            executor.submit(() -> {
                manager.getPlugins();
                return manager.getLoadResults();
            }).get(5, TimeUnit.SECONDS);
            completed.incrementAndGet();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            failure.compareAndSet(null, exception);
        } catch (ExecutionException | TimeoutException exception) {
            // Shutdown deliberately catches ordinary callback failures, so assertions belong to the test thread.
            failure.compareAndSet(null, exception);
        }
    }

    /**
     * Delegates lifecycle observations to the parent-loaded test so cross-thread snapshot access can be checked.
     */
    public static final class SnapshotProbe implements Plugin {
        private String id;

        /**
         * Creates an observation-only handler without acquiring resources.
         */
        SnapshotProbe() {
        }

        /**
         * Runs the configured initialization observation after capturing the canonical plugin ID.
         *
         * @param pluginData runtime descriptor supplied by the manager
         * @throws NullPointerException if {@code pluginData} is null
         */
        @Override
        public void onInitialize(PluginData pluginData) {
            id = pluginData.id();
            initializationProbe.accept(pluginData);
        }

        /**
         * Runs the configured shutdown observation with the same canonical ID.
         */
        @Override
        public void onShutdown() {
            shutdownProbe.accept(id);
        }
    }
}
