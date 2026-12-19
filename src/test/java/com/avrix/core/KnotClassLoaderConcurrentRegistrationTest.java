package com.avrix.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that {@link KnotClassLoader} serves resources while URLs are registered from concurrent threads.
 */
@DisplayName("KnotClassLoader concurrent URL registration verification")
class KnotClassLoaderConcurrentRegistrationTest {

    private static final int WORKERS = 8;
    private static final int RESOURCES_PER_WORKER = 25;

    @TempDir
    private Path tempDir;

    /**
     * Registers URLs and resolves resources from several threads at once, checking that no lookup fails or observes
     * corrupted content while the classpath is being extended.
     *
     * @throws Exception if fixture files cannot be written or a worker fails
     */
    @Test
    @Timeout(60)
    @DisplayName("Should resolve resources while URLs are added concurrently")
    void shouldResolveResourcesWhileAddingUrlsConcurrently() throws Exception {
        int total = WORKERS * RESOURCES_PER_WORKER;
        List<Path> directories = new ArrayList<>();
        for (int index = 0; index < total; index++) {
            Path directory = Files.createDirectories(tempDir.resolve("dir-" + index));
            Files.writeString(directory.resolve("res-" + index + ".txt"), "value-" + index);
            directories.add(directory);
        }

        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(WORKERS, Thread.ofVirtual().factory());
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int worker = 0; worker < WORKERS; worker++) {
                int base = worker * RESOURCES_PER_WORKER;
                tasks.add(() -> {
                    assertThat(start.await(10, TimeUnit.SECONDS)).as("registration start").isTrue();
                    for (int index = base; index < base + RESOURCES_PER_WORKER; index++) {
                        loader.addURL(directories.get(index).toUri().toURL());
                        URL resolved = loader.findResource("res-" + index + ".txt");
                        assertThat(resolved).isNotNull();
                        try (InputStream input = resolved.openStream()) {
                            assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8))
                                    .isEqualTo("value-" + index);
                        }
                    }
                    return null;
                });
            }

            List<Future<Void>> futures = new ArrayList<>();
            for (Callable<Void> task : tasks) {
                futures.add(executor.submit(task));
            }
            start.countDown();
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
            try {
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).as("registration worker cleanup").isTrue();
            } finally {
                loader.close();
            }
        }

        for (int index = 0; index < total; index++) {
            assertThat(loader.findResource("res-" + index + ".txt")).isNull();
        }
    }
}
