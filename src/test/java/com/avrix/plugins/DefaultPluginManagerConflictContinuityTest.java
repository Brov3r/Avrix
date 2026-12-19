package com.avrix.plugins;

import com.avrix.core.KnotClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static com.avrix.plugins.PluginManagerRegressionFixtures.marker;
import static com.avrix.plugins.PluginManagerRegressionFixtures.metadata;
import static com.avrix.plugins.PluginManagerRegressionFixtures.session;
import static com.avrix.plugins.PluginManagerRegressionFixtures.awaitCompletionOrBlockedOn;
import static com.avrix.plugins.PluginManagerRegressionFixtures.executor;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that conflict reports use lifetime providers and the actual serialized URL attachment order.
 */
class DefaultPluginManagerConflictContinuityTest {
    @TempDir
    private Path root;

    @Test
    void shouldReportNewConflictAgainstProviderLoadedOutsideScan() throws Exception {
        try (var state = session(root, false)) {
            Path original = jar(root.resolve("old.jar"), "base", "1.0.0", "",
                    Map.of("regression/Shared.class", marker("OLD")));
            state.manager().loadPlugin(new PluginData(original, null, null, metadata("base", "1.0.0").build()));
            jar(state.directory().resolve("child.jar"), "child", "1.0.0", "",
                    Map.of("regression/Shared.class", marker("NEW")));

            state.manager().loadPlugins();

            List<ClasspathConflict> first = state.manager().getClasspathConflicts();
            assertThat(first).singleElement().satisfies(conflict -> {
                assertThat(conflict.winnerPluginId()).isEqualTo("base");
                assertThat(conflict.pluginIds()).containsExactly("base", "child");
            });
            assertThat(marker(state.loader())).isEqualTo("OLD");

            state.manager().loadPlugins();
            assertThat(state.manager().getClasspathConflicts()).isEmpty();
            assertThat(first).hasSize(1);

            jar(state.directory().resolve("third.jar"), "third", "1.0.0", "",
                    Map.of("regression/Shared.class", marker("THIRD")));
            state.manager().loadPlugins();
            assertThat(state.manager().getClasspathConflicts()).singleElement().satisfies(conflict -> {
                assertThat(conflict.winnerPluginId()).isEqualTo("base");
                assertThat(conflict.pluginIds()).containsExactly("base", "child", "third");
            });
            assertThat(marker(state.loader())).isEqualTo("OLD");
        }
    }

    @Test
    void shouldPreserveRealWinnerWhenFirstAttachmentIsSuspendedBeforeDiagnostics() throws Exception {
        CountDownLatch firstAttached = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondRequested = new CountDownLatch(1);
        AtomicReference<Thread> firstThread = new AtomicReference<>();
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader()) {
            /**
             * Pauses A after its real registration to expose any gap before manager conflict bookkeeping.
             *
             * @param url archive being registered
             * @param indexClassResources whether the manager requested an index
             * @throws NullPointerException if {@code url} is null
             * @throws IllegalArgumentException if the URL cannot be represented as a valid URI
             * @throws IllegalStateException if the controlling test fails to release A or interrupts it
             */
            @Override
            public void addURL(URL url, boolean indexClassResources) {
                super.addURL(url, indexClassResources);
                if (url.getPath().endsWith("/a.jar")) {
                    firstAttached.countDown();
                    try {
                        if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("First attachment was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Attachment interrupted", exception);
                    }
                }
            }
        };
        try (var state = new PluginManagerRegressionFixtures.Session(root, false, loader, name -> {});
                var executor = executor(2)) {
            Path first = jar(root.resolve("a.jar"), "a", "1.0.0", "",
                    Map.of("regression/Shared.class", marker("A")));
            Path second = jar(root.resolve("b.jar"), "b", "1.0.0", "",
                    Map.of("regression/Shared.class", marker("B")));
            var a = executor.submit(() -> {
                firstThread.set(Thread.currentThread());
                state.manager().loadPlugin(new PluginData(first, null, null, metadata("a", "1.0.0").build()));
            });
            try {
                assertThat(firstAttached.await(10, TimeUnit.SECONDS)).isTrue();
                var b = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    secondRequested.countDown();
                    state.manager().loadPlugin(new PluginData(second, null, null, metadata("b", "1.0.0").build()));
                });
                try {
                    assertThat(secondRequested.await(10, TimeUnit.SECONDS)).isTrue();
                    awaitCompletionOrBlockedOn(b, secondThread.get(), firstThread.get());
                } finally {
                    releaseFirst.countDown();
                }
                a.get(10, TimeUnit.SECONDS);
                b.get(10, TimeUnit.SECONDS);
            } finally {
                releaseFirst.countDown();
            }

            assertThat(marker(loader)).isEqualTo("A");
            assertThat(state.manager().getClasspathConflicts()).singleElement().satisfies(conflict -> {
                assertThat(conflict.winnerPluginId()).isEqualTo("a");
                assertThat(conflict.pluginIds()).containsExactly("a", "b");
            });
        }
    }

}
