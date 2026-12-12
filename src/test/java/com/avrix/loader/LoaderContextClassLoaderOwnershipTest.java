package com.avrix.loader;

import com.avrix.core.KnotClassLoader;
import com.avrix.core.Metadata;
import com.avrix.plugins.PluginData;
import com.avrix.plugins.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import test.loader.TestGameProvider;

import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Covers restoration of a factory-owned TCCL without overwriting subsequent owners. */
class LoaderContextClassLoaderOwnershipTest {
    private ClassLoader previous;

    @BeforeEach
    void captureContextClassLoader() {
        previous = Thread.currentThread().getContextClassLoader();
    }

    @AfterEach
    void restoreContextClassLoader() {
        Thread.currentThread().setContextClassLoader(previous);
    }

    @Test
    void shouldRestoreTheCreatingThreadsPreviousClassLoader() {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        LoaderContext context = context(loader);
        try {
            context.close();
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(previous);
        } finally {
            context.close();
        }
    }

    @Test
    void shouldPreserveTheCallersReplacementEvenWhenCleanupChangesNothingElse() {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        LoaderContext context = context(loader);
        ClassLoader replacement = new ClassLoader(previous) { };
        try {
            Thread.currentThread().setContextClassLoader(replacement);
            context.close();
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(replacement);
        } finally {
            context.close();
        }
    }

    @Test
    void shouldRestoreAnOriginallyNullContextClassLoader() {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        LoaderContext context = new LoaderContext(loader, new TestGameProvider(), null, new EmptyPluginManager(),
                Thread.currentThread(), null);
        Thread.currentThread().setContextClassLoader(loader);
        try {
            context.close();
            assertThat(Thread.currentThread().getContextClassLoader()).isNull();
        } finally {
            context.close();
        }
    }

    @Test
    void shouldNeverChangeAnotherThreadsClassLoaderAndAllowOwnerRestorationLater() throws Exception {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        LoaderContext context = context(loader);
        Thread.currentThread().setContextClassLoader(loader);
        ClassLoader workerLoader = new ClassLoader(previous) { };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                Thread.currentThread().setContextClassLoader(workerLoader);
                context.close();
                assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(workerLoader);
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "context-close-regression");
        try {
            worker.start();
            worker.join(TimeUnit.SECONDS.toMillis(10));
            assertThat(worker.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(loader);
            context.close();
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(previous);
        } finally {
            context.close();
        }
    }

    @Test
    void shouldNotRestoreOverAReplacementInstalledDuringProviderCleanup() {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        ClassLoader replacement = new ClassLoader(previous) { };
        TestGameProvider provider = new TestGameProvider() {
            /** Preserves the replacement TCCL installed by provider cleanup. */
            @Override
            public void close() {
                Thread.currentThread().setContextClassLoader(replacement);
            }
        };
        LoaderContext context = new LoaderContext(loader, provider, null, new EmptyPluginManager(),
                Thread.currentThread(), previous);
        Thread.currentThread().setContextClassLoader(loader);
        try {
            context.close();
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(replacement);
        } finally {
            context.close();
        }
    }

    private LoaderContext context(KnotClassLoader loader) {
        return new LoaderContext(loader, new TestGameProvider(), null, new EmptyPluginManager(),
                Thread.currentThread(), previous);
    }

    private static final class EmptyPluginManager implements PluginManager {
        /** Accepts initialization without creating resources. */
        @Override
        public void init() {
        }

        /** Leaves the synthetic runtime without plugins. */
        @Override
        public void loadPlugins() {
        }

        /**
         * Accepts a synthetic container without executing code.
         *
         * @param container unused plugin descriptor
         */
        @Override
        public void loadPlugin(PluginData container) {
        }

        /**
         * Reports that no plugins are present.
         *
         * @return empty plugin map
         */
        @Override
        public Map<String, PluginData> getPlugins() {
            return Map.of();
        }

        /**
         * Preserves fixture order without dependency processing.
         *
         * @param candidates fixture descriptors
         * @return unchanged descriptor list
         */
        @Override
        public List<Metadata> resolvePluginLoadOrder(List<Metadata> candidates) {
            return candidates;
        }

        /** Releases the empty runtime without side effects. */
        @Override
        public void close() {
        }
    }
}
