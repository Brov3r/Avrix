package com.avrix.plugins;

import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.provider.DefaultLoaderProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import test.loader.TestGameProvider;
import test.plugin.PartiallyInitializedPlugin;
import test.plugin.PhaseTracker;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static com.avrix.plugins.PluginManagerRegressionFixtures.awaitCompletionOrBlockedOn;
import static com.avrix.plugins.PluginManagerRegressionFixtures.executor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies cleanup, reporting, and fail-fast behavior around irreversible plugin operations.
 */
public class PluginLifecycleSafetyTest {

    @TempDir
    private Path directory;

    /** Clears fixture events between tests. */
    @AfterEach
    public void reset() {
        PhaseTracker.reset();
    }

    /**
     * Verifies cleanup exactly once after failed initialization, with or without registered mixins.
     *
     * @param withMixins whether unsafe transformer state requires aborting startup
     * @throws IOException if fixture archives cannot be written or closed
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void shouldCleanUpFailedInitialization(boolean withMixins) throws IOException {
        jar("failing", "entrypoint: " + PartiallyInitializedPlugin.class.getName() + "\n"
                + (withMixins ? "mixins: [example.Mixin]\n" : ""));
        try (var loader = loader()) {
            var manager = manager(loader, name -> {}, false);
            manager.init();
            try {
                if (withMixins) {
                    assertThatThrownBy(manager::loadPlugins).hasMessageContaining("Plugin load failed: failing");
                } else {
                    manager.loadPlugins();
                }
                manager.close();
                assertThat(PhaseTracker.events()).containsExactly("init:partial", "shutdown:partial");
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies that preflight failures leave the active registrar untouched.
     *
     * @throws IOException if fixture archives cannot be written or closed
     */
    @Test
    public void shouldValidateWholePluginBeforeRegistration() throws IOException {
        jar("broken", "mixins: [example.Valid, example.Broken]\n");
        jar("independent", "");
        List<List<String>> batches = new ArrayList<>();
        List<String> registered = new ArrayList<>();
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Records configurations that incorrectly bypass fixture validation.
             *
             * @param name configuration requested for registration
             */
            @Override
            public void addMixin(String name) {
                registered.add(name);
            }

            /**
             * Records each batch and rejects the invalid declaration.
             *
             * @param names configurations submitted for preflight
             * @throws IllegalArgumentException if the batch contains the broken mixin
             */
            @Override
            public void validateMixins(Collection<String> names) {
                batches.add(List.copyOf(names));
                if (names.contains("example.Broken")) {
                    throw new IllegalArgumentException("Invalid mixin declaration");
                }
            }
        };
        try (var loader = loader()) {
            var manager = manager(loader, registrar, false);
            manager.init();
            try {
                manager.loadPlugins();
                assertThat(batches).containsExactly(List.of("example.Valid", "example.Broken"));
                assertThat(registered).isEmpty();
                assertThat(manager.getPlugins()).containsKey("independent").doesNotContainKey("broken");
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies that partial registration is fatal even in lenient mode.
     *
     * @throws IOException if fixture archives cannot be written or closed
     */
    @Test
    public void shouldAbortAfterPartialRegistration() throws IOException {
        jar("broken", "mixins: [example.Valid, example.Broken]\n");
        List<String> registered = new ArrayList<>();
        try (var loader = loader()) {
            var manager = manager(loader, name -> {
                registered.add(name);
                if (name.endsWith("Broken")) {
                    throw new IllegalStateException("Registration failure");
                }
            }, false);
            manager.init();
            try {
                assertThatThrownBy(manager::loadPlugins).hasMessageContaining("Plugin preparation failed: broken");
                assertThat(registered).containsExactly("example.Valid", "example.Broken");
                assertThat(manager.getLoadResults()).singleElement()
                        .extracting(PluginLoadResult::status).isEqualTo(PluginLoadStatus.FAILED);
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies reporting and strict behavior for an archive changed after approval.
     *
     * @param strict whether startup must fail
     * @throws IOException if fixture archives cannot be written or closed
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void shouldReportIntegrityFailure(boolean strict) throws IOException {
        Path path = jar("changed", "mixins: [example.ChangedMixin]\nentrypoint: test.plugin.LifecyclePlugin\n");
        var config = config(strict).withPluginsDirectory(directory.resolve("trusted"));
        PluginApprovalGate gate = (archive, metadata) -> {
            try {
                Files.writeString(path, "changed", StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return PluginApprovalGate.Status.APPROVED;
        };
        var archive = new PluginArchive(path.toFile(), "mod", "Mod", PluginArchive.SOURCE_MOD, Map.of(), false);
        try (var loader = loader()) {
            List<String> registered = new ArrayList<>();
            var manager = new DefaultPluginManager(config, loader, new TestGameProvider(), new DefaultLoaderProvider(),
                    registered::add, new PluginScanner(config, List.of(() -> List.of(archive))),
                    new PluginManifestParser(), gate);
            manager.init();
            try {
                if (strict) {
                    assertThatThrownBy(manager::loadPlugins).hasMessageContaining("Plugin preparation failed: changed");
                } else {
                    manager.loadPlugins();
                }
                assertThat(manager.getLoadResults()).singleElement().satisfies(result -> {
                    assertThat(result.status()).isEqualTo(PluginLoadStatus.FAILED);
                    assertThat(result.message()).contains("changed between approval and load");
                });
                assertThat(loader.getURLs()).isEmpty();
                assertThat(manager.isLoaded("changed")).isFalse();
                assertThat(registered).isEmpty();
                assertThat(PhaseTracker.events()).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    /**
     * Verifies that concurrent readers cannot republish a stale snapshot after a load or close.
     *
     * @throws Exception if fixture setup or concurrent work fails
     */
    @Test
    public void shouldPublishCurrentSnapshots() throws Exception {
        Path archive = jar("snapshot", "");
        try (var loader = loader(); var executor = executor(2)) {
            var manager = manager(loader, name -> {}, false);
            manager.init();
            try {
                for (boolean closing : List.of(false, true)) {
                    CountDownLatch copied = new CountDownLatch(1);
                    CountDownLatch release = new CountDownLatch(1);
                    CountDownLatch requested = new CountDownLatch(1);
                    AtomicReference<Thread> readerThread = new AtomicReference<>();
                    AtomicReference<Thread> writerThread = new AtomicReference<>();
                    suspendSnapshotAfterUserCopy(manager, readerThread, copied, release);
                    var reader = executor.submit(() -> {
                        readerThread.set(Thread.currentThread());
                        return manager.getPlugins();
                    });
                    try {
                        assertThat(copied.await(10, TimeUnit.SECONDS)).isTrue();
                        var writer = executor.submit(() -> {
                            writerThread.set(Thread.currentThread());
                            requested.countDown();
                            if (closing) {
                                manager.close();
                            } else {
                                manager.loadPlugin(new PluginData(archive, null, null, new Metadata.Builder()
                                        .id("snapshot").name("Snapshot").version("1.0.0").build()));
                            }
                        });
                        assertThat(requested.await(10, TimeUnit.SECONDS)).isTrue();
                        awaitCompletionOrBlockedOn(writer, writerThread.get(), readerThread.get());
                        release.countDown();
                        Map<String, PluginData> earlier = reader.get(10, TimeUnit.SECONDS);
                        writer.get(10, TimeUnit.SECONDS);
                        for (int attempt = 0; attempt < 3; attempt++) {
                            if (closing) {
                                assertThat(manager.getPlugins()).isEmpty();
                            } else {
                                assertThat(manager.getPlugins()).containsKey("snapshot");
                            }
                        }
                        assertThatThrownBy(earlier::clear).isInstanceOf(UnsupportedOperationException.class);
                    } finally {
                        release.countDown();
                    }
                }
            } finally {
                manager.close();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void suspendSnapshotAfterUserCopy(DefaultPluginManager manager, AtomicReference<Thread> reader,
                                                     CountDownLatch copied, CountDownLatch release)
            throws ReflectiveOperationException {
        Field core = DefaultPluginManager.class.getDeclaredField("corePlugins");
        core.setAccessible(true);
        var original = (List<Metadata>) core.get(manager);
        // Core enumeration follows the user-registry copy, making stale publication observable without sleeping.
        core.set(manager, new CopyOnWriteArrayList<Metadata>(original) {
            /**
             * Suspends only the designated snapshot reader after capturing this list's immutable iteration view.
             *
             * @return the original core descriptors in registration order
             * @throws AssertionError if the test fails to release the suspended snapshot
             */
            @Override
            public Iterator<Metadata> iterator() {
                Iterator<Metadata> iterator = super.iterator();
                if (Thread.currentThread() == reader.get()) {
                    copied.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("Snapshot reader was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Snapshot reader interrupted", exception);
                    }
                }
                return iterator;
            }
        });
        Field cache = DefaultPluginManager.class.getDeclaredField("cachedPlugins");
        cache.setAccessible(true);
        cache.set(manager, Map.of());
    }

    private DefaultPluginManager manager(KnotClassLoader loader, MixinRegistrar registrar, boolean strict) {
        var config = config(strict);
        return new DefaultPluginManager(config, loader, new TestGameProvider(), new DefaultLoaderProvider(), registrar,
                new PluginScanner(config), new PluginManifestParser());
    }

    /**
     * Verifies that lenient startup cannot turn a fatal JVM error into an ordinary failed-plugin report.
     *
     * @throws IOException if fixture archives cannot be written or closed
     */
    @Test
    public void shouldPropagateFatalEntrypointFailure() throws IOException {
        jar("fatal", "entrypoint: test.plugin.FatalPlugin\n");
        try (var loader = loader()) {
            var manager = manager(loader, name -> {}, false);
            manager.init();
            try {
                assertThatThrownBy(manager::loadPlugins).isInstanceOf(InternalError.class)
                        .hasMessage("Simulated fatal plugin failure");
                assertThat(manager.getLoadResults()).isEmpty();
            } finally {
                manager.close();
            }
        }
    }

    private LoaderConfig config(boolean strict) {
        return LoaderConfig.defaults()
                .withPluginsDirectory(directory)
                .withEnvironment(Environment.BOTH)
                .withStrict(strict);
    }

    private KnotClassLoader loader() {
        return new KnotClassLoader(new URL[0], getClass().getClassLoader());
    }

    private Path jar(String id, String extra) throws IOException {
        Path path = directory.resolve(id + ".jar");
        try (var output = new JarOutputStream(Files.newOutputStream(path))) {
            output.putNextEntry(new JarEntry("metadata.yml"));
            output.write(("schema: 1\nid: " + id + "\nname: " + id + "\nversion: 1.0.0\n" + extra)
                    .getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return path;
    }
}
