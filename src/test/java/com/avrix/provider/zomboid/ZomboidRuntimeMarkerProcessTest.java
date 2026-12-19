package com.avrix.provider.zomboid;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies independent marker owners in distinct JVMs using blocking pipe barriers.
 */
class ZomboidRuntimeMarkerProcessTest {
    @TempDir
    private Path directory;

    @Test
    void shouldBlockBothJvmPublishersOnTheOperatingSystemLockWithoutLosingAnOwner() throws Exception {
        Path cache = directory.resolve("cache");
        Path lua = Files.createDirectories(cache.resolve("Lua"));
        Path registry = lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME);
        try (Child first = startChild("first", cache, true);
                Child second = startChild("second", cache, true);
                FileChannel channel = FileChannel.open(lua.resolve("avrix-sessions.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            try (FileLock lock = channel.lock()) {
                assertThat(lock.isValid()).isTrue();
                assertThat(first.request("PROBE_LOCK")).isEqualTo("CONTENDED");
                assertThat(second.request("PROBE_LOCK")).isEqualTo("CONTENDED");
                first.send("START");
                second.send("START");
                assertThat(first.readLine()).isEqualTo("BLOCKED");
                assertThat(second.readLine()).isEqualTo("BLOCKED");
                assertThat(registry).doesNotExist();
            }

            first.finishActivation();
            second.finishActivation();
            List<String> owners = readOwners(registry);
            assertThat(owners).hasSize(2);
            assertThat(owners.stream().map(line -> line.split("\\|", -1)[0]).toList())
                    .doesNotHaveDuplicates();
            assertThat(owners.stream().map(line -> line.split("\\|", -1)[1]).toList())
                    .containsExactlyInAnyOrder(Long.toString(first.process.pid()), Long.toString(second.process.pid()));
            for (Child child : List.of(first, second)) {
                String[] identity = owners.stream()
                        .map(line -> line.split("\\|", -1))
                        .filter(fields -> fields[1].equals(Long.toString(child.process.pid())))
                        .findFirst().orElseThrow();
                child.process.info().startInstant().ifPresent(started ->
                        assertThat(Long.parseLong(identity[2])).isIn(0L, started.toEpochMilli()));
                assertThat(identity[3]).isEqualTo(OS.WINDOWS.isCurrentOs() ? "W" : "H");
                assertThat(child.privateMarker).isRegularFile();
                assertThat(child.privateMarker.getFileName().toString())
                        .isEqualTo(ZomboidRuntimeMarker.OWNER_PREFIX + identity[0] + ".marker");
            }
            assertThat(owners.stream().map(line -> line.split("\\|", -1)[4]).toList())
                    .containsExactlyInAnyOrder("L", "N");
            try (FileLock released = channel.tryLock()) {
                assertThat(released).as("both publishers must release the OS lock").isNotNull();
            }
            assertThat(first.request("CLOSE")).isEqualTo("CLOSED");
            assertThat(readOwners(registry)).hasSize(1)
                    .allSatisfy(line -> assertThat(line.split("\\|", -1)[1])
                            .isEqualTo(Long.toString(second.process.pid())));
            assertThat(second.request("VIEW")).isEqualTo("true");
            assertThat(second.request("CLOSE")).isEqualTo("CLOSED");
            assertThat(readOwners(registry)).isEmpty();
        }
    }

    @Test
    void shouldSerializeConcurrentOwnersWithinOneJvmWithABoundedProcessLifetime() throws Exception {
        Path cache = directory.resolve("cache");
        try (Child child = startChild("local-concurrency", cache, true)) {
            assertThat(child.request("LOCAL_CONCURRENT")).isEqualTo("SERIALIZED");
            assertThat(readOwners(cache.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME))).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void shouldKeepAnotherProcessVisibleInEitherCloseOrder(boolean sharedCache, boolean closeFirst)
            throws Exception {
        Path firstCache = directory.resolve("first-cache");
        Path secondCache = sharedCache ? firstCache : directory.resolve("second-cache");
        try (Child first = startChild("first", firstCache); Child second = startChild("second", secondCache)) {
            assertThat(first.process.pid()).isNotEqualTo(second.process.pid());
            assertThat(first.request("VIEW")).isEqualTo("true");
            assertThat(second.request("VIEW")).isEqualTo("true");
            Child closing = closeFirst ? first : second;
            Child surviving = closeFirst ? second : first;
            Path survivingCache = closeFirst ? secondCache : firstCache;
            assertThat(closing.request("CLOSE")).isEqualTo("CLOSED");
            assertThat(surviving.process.isAlive()).isTrue();
            assertThat(surviving.request("VIEW")).isEqualTo("true");
            assertThat(readOwners(survivingCache.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME)))
                    .hasSize(1).allSatisfy(line -> assertThat(line.split("\\|", -1)[1])
                            .isEqualTo(Long.toString(surviving.process.pid())));
            assertThat(surviving.request("CLOSE")).isEqualTo("CLOSED");
            assertThat(first.privateMarker).doesNotExist();
            assertThat(second.privateMarker).doesNotExist();
            for (Path cacheRoot : new LinkedHashSet<>(List.of(firstCache, secondCache))) {
                assertThat(readOwners(cacheRoot.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME))).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldPruneACrashedProcessWithoutRemovingTheSurvivor(boolean killFirst) throws Exception {
        Path cache = directory.resolve("cache");
        try (Child first = startChild("first", cache); Child second = startChild("second", cache)) {
            Child crashed = killFirst ? first : second;
            Child surviving = killFirst ? second : first;
            crashed.kill();
            assertThat(surviving.request("VIEW")).isEqualTo("true");
            if (OS.WINDOWS.isCurrentOs()) {
                assertThat(crashed.privateMarker).doesNotExist();
            }
            try (var replacement = new ZomboidRuntimeMarker()) {
                assertThat(replacement.activate(cache)).hasSize(1);
                List<String> owners = readOwners(cache.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME));
                assertThat(owners).hasSize(2).allSatisfy(line ->
                        assertThat(line.split("\\|", -1)[1]).isNotEqualTo(Long.toString(crashed.process.pid())));
                assertThat(crashed.privateMarker).doesNotExist();
                assertThat(surviving.request("VIEW")).isEqualTo("true");
            }
            assertThat(surviving.request("VIEW")).isEqualTo("true");
        }
    }

    private Child startChild(String name, Path cache) throws Exception {
        return startChild(name, cache, false);
    }

    private Child startChild(String name, Path cache, boolean deferred) throws Exception {
        Path cwd = Files.createDirectories(directory.resolve(name));
        Path logback = directory.resolve("logback.xml");
        Files.writeString(logback, "<configuration><root level=\"OFF\"/></configuration>");
        Path executable = Path.of(System.getProperty("java.home"), "bin",
                OS.WINDOWS.isCurrentOs() ? "java.exe" : "java");
        ProcessBuilder builder = new ProcessBuilder(executable.toString(),
                "-Duser.home=" + cwd.resolve("home"),
                "-Djava.io.tmpdir=" + cwd,
                "-Davrix.log.dir=" + cwd.resolve("logs"),
                "-Dlogback.configurationFile=" + logback,
                "-cp", childClasspath(), MarkerChild.class.getName(), cache.toString(), Boolean.toString(deferred))
                .directory(cwd.toFile())
                .redirectError(cwd.resolve("stderr.txt").toFile());
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        Process process = builder.start();
        Child child = new Child(process);
        try {
            String[] ready = child.readLine().split("\\|", 3);
            assertThat(ready[0]).isEqualTo("READY");
            assertThat(Long.parseLong(ready[1])).isEqualTo(process.pid());
            if (!deferred) {
                child.privateMarker = Path.of(ready[2]);
            }
            return child;
        } catch (Exception | AssertionError e) {
            child.close();
            throw e;
        }
    }

    private static List<String> readOwners(Path registry) throws Exception {
        List<String> lines = Files.readAllLines(registry, StandardCharsets.US_ASCII);
        assertThat(lines).hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines.getFirst()).isEqualTo(ZomboidRuntimeMarker.REGISTRY_HEADER);
        assertThat(lines.getLast()).isEqualTo("END");
        List<String> owners = lines.subList(1, lines.size() - 1);
        assertThat(owners).allSatisfy(line -> assertThat(line).matches(
                "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\|[1-9][0-9]*\\|[0-9]+\\|[WH]\\|[LN]"));
        return owners;
    }

    private String childClasspath() throws Exception {
        var paths = new LinkedHashSet<String>();
        for (ClassLoader loader = getClass().getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        paths.add(Path.of(url.toURI()).toAbsolutePath().normalize().toString());
                    }
                }
            }
        }
        for (Class<?> type : List.of(MarkerChild.class, ZomboidRuntimeMarker.class)) {
            paths.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString()).forEach(paths::add);
        return String.join(File.pathSeparator, paths);
    }

    private static final class Child implements AutoCloseable {
        private final Process process;
        private final BufferedReader output;
        private final PrintWriter input;
        private final ExecutorService reader = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("marker-child-output").factory());
        private Path privateMarker;

        private Child(Process process) {
            this.process = process;
            output = process.inputReader(StandardCharsets.UTF_8);
            input = new PrintWriter(process.outputWriter(StandardCharsets.UTF_8), true);
        }

        private String readLine() throws Exception {
            var result = reader.submit(output::readLine);
            try {
                String line = result.get(20, TimeUnit.SECONDS);
                assertThat(line).as("child protocol output").isNotNull();
                return line;
            } finally {
                result.cancel(true);
            }
        }

        private void send(String command) {
            input.println(command);
            assertThat(input.checkError()).as("child protocol input").isFalse();
        }

        private String request(String command) throws Exception {
            send(command);
            return readLine();
        }

        private void finishActivation() throws Exception {
            String[] active = request("RESULT").split("\\|", 2);
            assertThat(active[0]).isEqualTo("ACTIVE");
            privateMarker = Path.of(active[1]);
        }

        private void kill() throws Exception {
            process.destroyForcibly();
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        }

        /**
         * Stops only this test's child and releases its protocol streams.
         *
         * @throws Exception if the child fails to exit or its streams cannot be closed
         */
        @Override
        public void close() throws Exception {
            try {
                if (process.isAlive()) {
                    input.println("EXIT");
                    if (!process.waitFor(20, TimeUnit.SECONDS)) {
                        kill();
                    } else {
                        assertThat(process.exitValue()).isZero();
                    }
                }
            } finally {
                try {
                    if (process.isAlive()) {
                        kill();
                    }
                } finally {
                    reader.shutdownNow();
                    try {
                        input.close();
                    } finally {
                        assertThat(reader.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
                        output.close();
                        process.getErrorStream().close();
                    }
                }
            }
        }
    }

    /**
     * Child JVM entrypoint that holds one owner and reports its own marker visibility.
     */
    public static final class MarkerChild {
        private MarkerChild() {
        }

        /**
         * Publishes one owner and handles blocking pipe commands without launching a game.
         *
         * @param args isolated cache root followed by whether activation waits for a protocol command
         * @throws Exception if marker publication or protocol IO fails
         * @throws IllegalArgumentException if the protocol command is unknown
         */
        public static void main(String[] args) throws Exception {
            Path cache = Path.of(args[0]);
            try (var runtime = new ZomboidRuntimeMarker();
                    var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                    var output = new PrintWriter(new FileOutputStream(FileDescriptor.out), true,
                            StandardCharsets.UTF_8)) {
                String pid = Long.toString(ProcessHandle.current().pid());
                Path ownMarker = null;
                if (!Boolean.parseBoolean(args[1])) {
                    requireActivated(runtime.activate(cache));
                    ownMarker = ownMarker(cache);
                }
                output.println("READY|" + pid + "|" + (ownMarker == null ? "-" : ownMarker));
                FutureTask<List<Path>> activation = null;
                String command;
                while ((command = input.readLine()) != null) {
                    switch (command) {
                        case "LOCAL_CONCURRENT" -> {
                            verifyLocalConcurrency(cache);
                            output.println("SERIALIZED");
                        }
                        case "PROBE_LOCK" -> {
                            try (FileChannel channel = FileChannel.open(cache.resolve("Lua")
                                    .resolve("avrix-sessions.lock"), StandardOpenOption.WRITE);
                                    FileLock lock = channel.tryLock()) {
                                output.println(lock == null ? "CONTENDED" : "UNEXPECTEDLY_ACQUIRED");
                            }
                        }
                        case "START" -> {
                            activation = new FutureTask<>(() -> runtime.activate(cache));
                            Thread worker = Thread.ofPlatform().daemon().name("marker-publisher").unstarted(activation);
                            worker.start();
                            awaitFileLock(worker, activation);
                            output.println("BLOCKED");
                        }
                        case "RESULT" -> {
                            requireActivated(activation.get(20, TimeUnit.SECONDS));
                            ownMarker = ownMarker(cache);
                            output.println("ACTIVE|" + ownMarker);
                        }
                        case "VIEW" -> output.println(Files.isRegularFile(ownMarker));
                        case "CLOSE" -> {
                            runtime.close();
                            output.println("CLOSED");
                        }
                        case "EXIT" -> {
                            return;
                        }
                        default -> throw new IllegalArgumentException("Unexpected marker test command: " + command);
                    }
                }
            }
        }

        private static void requireActivated(List<Path> paths) {
            if (paths.size() != 1) {
                throw new IllegalStateException("Marker activation failed");
            }
        }

        private static Path ownMarker(Path cache) throws Exception {
            Path lua = cache.resolve("Lua");
            // Do not impose a Windows delete-sharing requirement on an independently publishing owner.
            try (FileChannel channel = FileChannel.open(lua.resolve("avrix-sessions.lock"), StandardOpenOption.WRITE);
                    FileLock lock = channel.lock()) {
                assertThat(lock.isValid()).isTrue();
                List<String> records = readOwners(lua.resolve(ZomboidRuntimeMarker.REGISTRY_NAME));
                String pid = Long.toString(ProcessHandle.current().pid());
                String ownId = records.stream().filter(line -> {
                    String[] fields = line.split("\\|", -1);
                    return fields[1].equals(pid);
                }).map(line -> line.split("\\|", -1)[0]).findFirst().orElseThrow();
                return lua.resolve(ZomboidRuntimeMarker.OWNER_PREFIX + ownId + ".marker");
            }
        }

        private static void verifyLocalConcurrency(Path cache) throws Exception {
            var barrier = new CyclicBarrier(3);
            try (var first = new ZomboidRuntimeMarker(); var second = new ZomboidRuntimeMarker()) {
                var executor = Executors.newFixedThreadPool(2);
                try {
                    var firstResult = executor.submit(() -> {
                        barrier.await(20, TimeUnit.SECONDS);
                        return first.activate(cache);
                    });
                    var secondResult = executor.submit(() -> {
                        barrier.await(20, TimeUnit.SECONDS);
                        return second.activate(cache);
                    });
                    barrier.await(20, TimeUnit.SECONDS);
                    List<Path> firstPaths = firstResult.get(20, TimeUnit.SECONDS);
                    List<Path> secondPaths = secondResult.get(20, TimeUnit.SECONDS);
                    assertThat(firstPaths).hasSize(1);
                    assertThat(secondPaths).hasSize(1).doesNotContainAnyElementsOf(firstPaths);
                    assertThat(readOwners(cache.resolve("Lua").resolve(ZomboidRuntimeMarker.REGISTRY_NAME))).hasSize(2);
                } finally {
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
                }
            }
        }

        private static void awaitFileLock(Thread worker, FutureTask<List<Path>> activation) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                if (activation.isDone()) {
                    activation.get();
                    throw new IllegalStateException("Publisher did not wait for the parent's OS lock");
                }
                // Observe the public blocking call while the parent still owns this exact file's OS lock.
                if (Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(FileChannel.class.getName())
                                && frame.getMethodName().equals("lock"))) {
                    return;
                }
                Thread.yield();
            }
            throw new IllegalStateException("Publisher never reached the registry FileChannel.lock call");
        }
    }
}
