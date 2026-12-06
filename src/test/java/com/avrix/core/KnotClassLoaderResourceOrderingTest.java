package com.avrix.core;

import test.support.AvrixTestFixtures;
import test.support.ProbeClass;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
    Path tempDir;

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
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger earlyHits = new AtomicInteger();
        AtomicInteger lateHits = new AtomicInteger();
        AtomicInteger nullHits = new AtomicInteger();
        AtomicInteger codeSourceMismatches = new AtomicInteger();
        AtomicInteger loadFailures = new AtomicInteger();

        for (int iteration = 0; iteration < ITERATIONS; iteration++) {
            try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
                loader.addURL(earlyUrl, earlyIndexed);
                ExecutorService pool = Executors.newFixedThreadPool(READERS);
                CountDownLatch ready = new CountDownLatch(READERS);
                CountDownLatch start = new CountDownLatch(1);
                AtomicBoolean running = new AtomicBoolean(true);
                List<Future<Void>> futures = new ArrayList<>();
                for (int reader = 0; reader < READERS; reader++) {
                    Callable<Void> task = () -> {
                        ready.countDown();
                        start.await();
                        while (running.get()) {
                            inspect(loader.findResource(PROBE_RESOURCE), earlyName, lateName,
                                    reads, earlyHits, lateHits, nullHits);
                            inspect(loader.getResource(PROBE_RESOURCE), earlyName, lateName,
                                    reads, earlyHits, lateHits, nullHits);
                        }
                        return null;
                    };
                    futures.add(pool.submit(task));
                }
                ready.await();
                start.countDown();
                loader.addURL(lateUrl, lateIndexed);
                running.set(false);
                pool.shutdown();
                if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
                for (Future<Void> future : futures) {
                    future.get();
                }

                inspect(loader.findResource(PROBE_RESOURCE), earlyName, lateName,
                        reads, earlyHits, lateHits, nullHits);
                try {
                    Class<?> loaded = loader.loadClass(ProbeClass.class.getName());
                    CodeSource source = loaded.getProtectionDomain().getCodeSource();
                    URL location = source == null ? null : source.getLocation();
                    if (location == null || !location.toString().contains(earlyName)) {
                        codeSourceMismatches.incrementAndGet();
                    }
                } catch (Throwable failure) {
                    loadFailures.incrementAndGet();
                }
            }
        }

        assertThat(reads.get()).isPositive();
        assertThat(earlyHits.get()).isPositive();
        assertThat(lateHits.get()).as("lookups resolving the later URL").isZero();
        assertThat(nullHits.get()).as("lookups returning no resource").isZero();
        assertThat(codeSourceMismatches.get()).as("classes loaded from the later URL").isZero();
        assertThat(loadFailures.get()).as("class load failures").isZero();
    }

    private static void inspect(
            URL resource,
            String earlyName,
            String lateName,
            AtomicInteger reads,
            AtomicInteger earlyHits,
            AtomicInteger lateHits,
            AtomicInteger nullHits
    ) {
        reads.incrementAndGet();
        if (resource == null) {
            nullHits.incrementAndGet();
        } else if (resource.toString().contains(earlyName)) {
            earlyHits.incrementAndGet();
        } else if (resource.toString().contains(lateName)) {
            lateHits.incrementAndGet();
        } else {
            lateHits.incrementAndGet();
        }
    }
}
