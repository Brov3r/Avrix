package com.avrix.core;

import test.support.AvrixTestFixtures;
import test.support.ProbeClass;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.file.Path;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stress tests for resource ordering while {@link KnotClassLoader#addURL(URL, boolean)} runs concurrently
 * with resource lookups.
 */
@DisplayName("KnotClassLoader concurrent addURL/findResource ordering")
class KnotClassLoaderResourceOrderingTest {

    private static final String PROBE_RESOURCE = ProbeClass.class.getName().replace('.', '/') + ".class";
    private static final int ITERATIONS = 50;
    private static final int READERS = 4;

    @TempDir
    private Path tempDir;

    @Test
    @DisplayName("A later non-indexed URL never shadows an earlier indexed URL")
    void laterNonIndexedUrlDoesNotShadowEarlierIndexedUrl() throws Exception {
        stressEarlierWins("early-indexed.jar", true, "late-non-indexed.jar", false, false);
    }

    @Test
    @DisplayName("A later indexed URL never shadows an earlier non-indexed URL")
    void laterIndexedUrlDoesNotShadowEarlierNonIndexedUrl() throws Exception {
        stressEarlierWins("early-non-indexed.jar", false, "late-indexed.jar", true, true);
    }

    @Test
    void shouldKeepEarlierWinnerDuringPrecollectedIndexPublication() throws Exception {
        Path early = tempDir.resolve("early.jar");
        Path late = tempDir.resolve("late.jar");
        byte[] bytes = AvrixTestFixtures.classBytes(ProbeClass.class);
        AvrixTestFixtures.writeJar(early, Map.of(PROBE_RESOURCE, bytes));
        AvrixTestFixtures.writeJar(late, Map.of(PROBE_RESOURCE, bytes, "padding/Only.class", new byte[]{1}));
        PausingEntries entries = new PausingEntries();
        ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            loader.addURL(early.toUri().toURL(), false);
            URL expected = loader.findResource(PROBE_RESOURCE);
            assertThat(expected).isNotNull();
            try {
                Future<?> registration = executor.submit(() -> {
                    try {
                        loader.addURL(late.toUri().toURL(), true, entries);
                    } catch (Exception failure) {
                        throw new IllegalStateException("Late registration failed", failure);
                    }
                });
                assertThat(entries.indexingPaused.await(5, TimeUnit.SECONDS)).as("index publication hook").isTrue();
                assertThat(registration.isDone()).as("registration is still inside index construction").isFalse();
                assertThat(loader.findIndexedResource(PROBE_RESOURCE)).isNull();
                assertThat(loader.findResource(PROBE_RESOURCE)).isEqualTo(expected);
                assertThat(loader.getResource(PROBE_RESOURCE)).isEqualTo(expected);
                Class<?> actual = loader.loadClass(ProbeClass.class.getName());
                assertThat(actual.getClassLoader()).isSameAs(loader);
                assertThat(actual.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(early.toUri().toURL());

                entries.releaseIndexing.countDown();
                registration.get(5, TimeUnit.SECONDS);
                assertThat(entries.fullyIterated).as("index construction consumed both entries").isTrue();
                assertThat(loader.findResource(PROBE_RESOURCE)).isEqualTo(expected);
                assertThat(loader.getURLs()).containsExactly(early.toUri().toURL(), late.toUri().toURL());
            } finally {
                entries.releaseIndexing.countDown();
                executor.shutdownNow();
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).as("index writer cleanup").isTrue();
            }
        }
    }

    private void stressEarlierWins(
            String earlyName,
            boolean earlyIndexed,
            String lateName,
            boolean lateIndexed,
            boolean addLateFillerEntries
    ) throws Exception {
        byte[] probeBytes = AvrixTestFixtures.classBytes(ProbeClass.class);
        Path earlyJar = tempDir.resolve(earlyName);
        Path lateJar = tempDir.resolve(lateName);
        AvrixTestFixtures.writeJar(earlyJar, Map.of(PROBE_RESOURCE, probeBytes));

        Map<String, byte[]> lateEntries = new LinkedHashMap<>();
        lateEntries.put(PROBE_RESOURCE, probeBytes);
        if (addLateFillerEntries) {
            for (int index = 0; index < 1000; index++) {
                lateEntries.put("filler/C" + index + ".class", new byte[]{1});
            }
        }
        AvrixTestFixtures.writeJar(lateJar, lateEntries);

        URL earlyUrl = earlyJar.toUri().toURL();
        URL lateUrl = lateJar.toUri().toURL();
        for (int iteration = 0; iteration < ITERATIONS; iteration++) {
            try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
                loader.addURL(earlyUrl, earlyIndexed);
                ExecutorService pool = Executors.newFixedThreadPool(READERS, Thread.ofVirtual().factory());
                CountDownLatch firstReads = new CountDownLatch(READERS);
                CountDownLatch publishedReads = new CountDownLatch(READERS);
                AtomicBoolean published = new AtomicBoolean();
                AtomicBoolean running = new AtomicBoolean(true);
                List<Future<Integer>> futures = new ArrayList<>();
                URL expected = loader.findResource(PROBE_RESOURCE);
                assertThat(expected).isNotNull();
                try {
                    for (int reader = 0; reader < READERS; reader++) {
                        futures.add(pool.submit(() -> {
                            int reads = 0;
                            boolean acknowledgedPublication = false;
                            do {
                                boolean afterPublication = published.get();
                                assertThat(loader.findResource(PROBE_RESOURCE)).isEqualTo(expected);
                                assertThat(loader.getResource(PROBE_RESOURCE)).isEqualTo(expected);
                                if (reads++ == 0) {
                                    firstReads.countDown();
                                }
                                if (afterPublication && !acknowledgedPublication) {
                                    acknowledgedPublication = true;
                                    publishedReads.countDown();
                                }
                            }
                            while (running.get() && !Thread.currentThread().isInterrupted());
                            assertThat(acknowledgedPublication).as("reader saw the extended classpath").isTrue();
                            return reads;
                        }));
                    }
                    awaitReaders(firstReads, futures, "every worker must read before registration");
                    loader.addURL(lateUrl, lateIndexed);
                    published.set(true);
                    awaitReaders(publishedReads, futures, "every worker must read after registration");
                    running.set(false);
                    for (Future<Integer> future : futures) {
                        assertThat(future.get(10, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(2);
                    }
                    assertThat(loader.findResource(PROBE_RESOURCE)).isEqualTo(expected);
                    Class<?> loaded = loader.loadClass(ProbeClass.class.getName());
                    assertThat(loaded.getClassLoader()).isSameAs(loader);
                    assertThat(loaded.getProtectionDomain().getCodeSource().getLocation()).isEqualTo(earlyUrl);
                } finally {
                    running.set(false);
                    pool.shutdownNow();
                    assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).as("reader cleanup").isTrue();
                }
            }
        }
    }

    private static void awaitReaders(CountDownLatch reads, List<Future<Integer>> futures, String description)
            throws Exception {
        boolean finished = reads.await(10, TimeUnit.SECONDS);
        if (!finished) {
            for (Future<Integer> future : futures) {
                if (future.isDone()) {
                    future.get(5, TimeUnit.SECONDS);
                }
            }
        }
        assertThat(finished).as(description).isTrue();
    }

    private static final class PausingEntries extends AbstractCollection<String> {
        private final CountDownLatch indexingPaused = new CountDownLatch(1);
        private final CountDownLatch releaseIndexing = new CountDownLatch(1);
        private boolean fullyIterated;

        /**
         * Reports the two supplied index entries without starting iteration.
         *
         * @return the number of fixture entries
         */
        @Override
        public int size() {
            return 2;
        }

        /**
         * Pauses after the duplicate entry has been offered to the loader's index.
         *
         * @return a fresh index-entry iterator
         */
        @Override
        public Iterator<String> iterator() {
            return new Iterator<>() {
                private int position;

                /**
                 * Exposes a controlled window between publication of the two supplied entries.
                 *
                 * @return whether another entry exists
                 * @throws AssertionError if the test does not release index construction
                 */
                @Override
                public boolean hasNext() {
                    if (position == 1) {
                        indexingPaused.countDown();
                        try {
                            if (!releaseIndexing.await(10, TimeUnit.SECONDS)) {
                                throw new AssertionError("Index construction was not released");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError("Index construction interrupted", interrupted);
                        }
                    }
                    fullyIterated = position == size();
                    return position < size();
                }

                /**
                 * Supplies the duplicate before a harmless padding entry.
                 *
                 * @return the next class resource path
                 * @throws NoSuchElementException if both entries were consumed
                 */
                @Override
                public String next() {
                    return switch (position++) {
                        case 0 -> PROBE_RESOURCE;
                        case 1 -> "padding/Only.class";
                        default -> throw new NoSuchElementException();
                    };
                }
            };
        }
    }
}
