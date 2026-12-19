package com.avrix.provider.zomboid;

import com.avrix.api.PluginApprovalGate;
import com.avrix.api.PluginArchive;
import com.avrix.core.Environment;
import com.avrix.core.Metadata;
import com.avrix.provider.zomboid.approval.ZomboidApprovalDecision;
import com.avrix.provider.zomboid.approval.ZomboidApprovalResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies approval-store merging across stale snapshots, threads, and independent JVMs.
 */
@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
public class ApprovalStoreConcurrencyTest {

    @TempDir
    private Path directory;

    /**
     * Verifies that saving from a stale gate does not discard another gate's decision.
     *
     * @throws Exception if fixture files cannot be written or read
     */
    @Test
    public void shouldMergeStaleSnapshots() throws Exception {
        var first = gate(directory, true);
        var second = gate(directory, false);
        queue(first, directory, 1);
        queue(second, directory, 2);
        first.flushPending();
        second.flushPending();
        assertSaved(directory, 2);
    }

    /**
     * Verifies that overlapping same-JVM writers do not fail with overlapping file locks.
     *
     * @throws Exception if concurrent work or fixture IO fails
     */
    @Test
    @Timeout(20)
    public void shouldSerializeLocalWriters() throws Exception {
        List<ZomboidPluginApprovalGate> gates = new ArrayList<>();
        for (int index = 1; index <= 8; index++) {
            var gate = gate(directory, index % 2 == 1);
            queue(gate, directory, index);
            gates.add(gate);
        }
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(gates.size());
        var executor = Executors.newFixedThreadPool(gates.size(), Thread.ofVirtual().factory());
        try {
            var futures = gates.stream().map(gate -> executor.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                gate.flushPending();
                return null;
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (var future : futures) {
                future.get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
            boolean interrupted = Thread.interrupted();
            try {
                assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).as("store writers stopped").isTrue();
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        assertSaved(directory, gates.size());
    }

    /**
     * Verifies merging when separate JVMs load the initial snapshot before either saves.
     *
     * @throws Exception if the child JVMs or fixture IO fail
     */
    @Test
    @Timeout(45)
    public void shouldMergeIndependentProcesses() throws Exception {
        List<Process> children = new ArrayList<>();
        try {
            for (int index = 1; index <= 2; index++) {
                String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
                children.add(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                        "-Davrix.log.dir=" + directory.resolve("logs-" + index), "-cp", childClasspath(),
                        SaveChild.class.getName(), directory.toString(), Integer.toString(index))
                        .redirectErrorStream(true).redirectOutput(directory.resolve("child-" + index + ".txt").toFile())
                        .start());
            }
            awaitChildrenReady(directory, children, 20);
            try (FileChannel lockChannel = FileChannel.open(directory.resolve("plugin-approvals.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock lock = lockChannel.lock()) {
                assertThat(lock.isValid()).isTrue();
                Files.createFile(directory.resolve("save"));
                awaitChildrenReady(directory, children, 5, "attempt-");
                for (Process child : children) {
                    assertThat(child.waitFor(200, TimeUnit.MILLISECONDS))
                            .as("a released writer must wait for the parent-owned store lock").isFalse();
                }
                assertThat(directory.resolve("plugin-approvals.txt")).doesNotExist();
                for (int index = 1; index <= children.size(); index++) {
                    assertThat(directory.resolve("saved-" + index)).doesNotExist();
                }
            }
            for (int index = 0; index < children.size(); index++) {
                Process child = children.get(index);
                assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).withFailMessage(
                        Files.readString(directory.resolve("child-" + (index + 1) + ".txt")))
                        .isZero();
            }
            assertSaved(directory, 2);
        } finally {
            for (Process child : children) {
                if (child.isAlive()) {
                    child.destroyForcibly();
                }
            }
            boolean interrupted = Thread.interrupted();
            try {
                for (Process child : children) {
                    try {
                        assertThat(child.waitFor(5, TimeUnit.SECONDS)).as("child %s stopped", child.pid()).isTrue();
                    } finally {
                        child.getOutputStream().close();
                        child.getInputStream().close();
                        child.getErrorStream().close();
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Verifies that a contended file lock times out while keeping the decision queued for a later flush.
     *
     * @throws Exception if the holder process or fixture IO fails
     */
    @Test
    @Timeout(30)
    public void shouldKeepUnsavedDecisionAfterWriteLockTimeout() throws Exception {
        Path release = directory.resolve("release-lock");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-Davrix.log.dir=" + directory.resolve("logs-holder"), "-cp", childClasspath(),
                LockHolder.class.getName(), directory.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("child-1.txt").toFile())
                .start();
        try {
            awaitChildrenReady(directory, List.of(holder), 20);
            var gate = gate(directory, true);
            queue(gate, directory, 1);
            long started = System.nanoTime();
            gate.flushPending();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(elapsedMillis).isBetween(4_000L, 15_000L);
            assertThat(directory.resolve("plugin-approvals.txt")).doesNotExist();
            var archive = new PluginArchive(directory.resolve("plugin-1.jar").toFile(),
                    "mod-1", "Mod", "mod", Map.of(), false);
            assertThat(gate.evaluate(archive,
                    new Metadata.Builder().id("plugin-1").name("Plugin").version("1.0.0").build(), hash(1)))
                    .isEqualTo(PluginApprovalGate.Status.APPROVED);

            Files.createFile(release);
            assertThat(holder.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(holder.exitValue()).withFailMessage(Files.readString(directory.resolve("child-1.txt")))
                    .isZero();

            gate.flushPending();
            assertSaved(directory, 1);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                if (Files.notExists(release)) {
                    Files.createFile(release);
                }
                if (holder.isAlive()) {
                    holder.destroyForcibly();
                }
                assertThat(holder.waitFor(5, TimeUnit.SECONDS)).as("lock holder stopped").isTrue();
            } finally {
                holder.getOutputStream().close();
                holder.getInputStream().close();
                holder.getErrorStream().close();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static ZomboidPluginApprovalGate gate(Path root, boolean allow) {
        return new ZomboidPluginApprovalGate(root, Environment.CLIENT, "prompt", entries ->
                new ZomboidApprovalResponse(true, entries.stream()
                        .map(entry -> new ZomboidApprovalDecision(entry.sha256(), allow)).toList()));
    }

    private static void queue(ZomboidPluginApprovalGate gate, Path root, int index) throws Exception {
        Path archive = Files.writeString(root.resolve("plugin-" + index + ".jar"), "plugin-" + index);
        gate.evaluate(new PluginArchive(archive.toFile(), "mod-" + index, "Mod", "mod", Map.of(), false),
                new Metadata.Builder().id("plugin-" + index).name("Plugin").version("1.0.0").build(), hash(index));
    }

    private static String hash(int index) {
        return "%064x".formatted(index);
    }

    private static void assertSaved(Path root, int count) throws Exception {
        String saved = Files.readString(root.resolve("plugin-approvals.txt"));
        for (int index = 1; index <= count; index++) {
            assertThat(saved).contains("APPROVAL\t" + hash(index) + "\t" + (index % 2 == 1) + "\t");
        }
        try (var files = Files.list(root)) {
            assertThat(files.filter(path -> path.toString().endsWith(".tmp"))).isEmpty();
        }
        var reload = new ZomboidPluginApprovalGate(root, Environment.CLIENT, "deny-new", null);
        for (int index = 1; index <= count; index++) {
            var archive = new PluginArchive(root.resolve("plugin-" + index + ".jar").toFile(),
                    "mod", "Mod", "mod", Map.of(), false);
            assertThat(reload.evaluate(archive, null, hash(index)))
                    .isEqualTo(index % 2 == 1 ? PluginApprovalGate.Status.APPROVED : PluginApprovalGate.Status.DENIED);
        }
    }

    private static void awaitChildrenReady(Path root, List<Process> children, int timeoutSeconds) throws Exception {
        awaitChildrenReady(root, children, timeoutSeconds, "ready-");
    }

    private static void awaitChildrenReady(Path root, List<Process> children, int timeoutSeconds, String prefix)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            boolean ready = true;
            for (int index = 1; index <= children.size(); index++) {
                if (!Files.isRegularFile(root.resolve(prefix + index))) {
                    ready = false;
                    break;
                }
            }
            if (ready) {
                return;
            }

            for (int index = 0; index < children.size(); index++) {
                int childIndex = index + 1;
                if (!children.get(index).isAlive() && !Files.isRegularFile(root.resolve(prefix + childIndex))) {
                    throw new IllegalStateException(
                            "Child " + childIndex + " exited before readiness: " + childOutput(root, childIndex)
                    );
                }
            }
            Thread.sleep(10L);
        }
        throw new IllegalStateException(
                "Timed out waiting for child readiness: " + childOutputs(root, children.size())
        );
    }

    private static String childOutput(Path root, int index) throws Exception {
        Path output = root.resolve("child-" + index + ".txt");
        return Files.isRegularFile(output) ? Files.readString(output) : "<no output>";
    }

    private static String childOutputs(Path root, int count) throws Exception {
        StringBuilder builder = new StringBuilder();
        for (int index = 1; index <= count; index++) {
            if (builder.length() > 0) {
                builder.append(" | ");
            }
            builder.append("child-").append(index).append(": ").append(childOutput(root, index));
        }
        return builder.toString();
    }

    private String childClasspath() throws Exception {
        var paths = new LinkedHashSet<String>();
        for (ClassLoader loader = getClass().getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (var url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        paths.add(Path.of(url.toURI()).toAbsolutePath().toString());
                    }
                }
            }
        }
        Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(path -> Path.of(path).toAbsolutePath().toString()).forEach(paths::add);
        return String.join(File.pathSeparator, paths);
    }

    /**
     * Independent store writer used to exercise the operating system file lock.
     */
    public static final class SaveChild {

        private SaveChild() {
        }

        /**
         * Loads a gate, signals readiness, and saves after the parent releases both processes.
         *
         * @param args store directory and writer index
         * @throws Exception if coordination or store IO fails
         * @throws IllegalStateException if the parent does not release the writers or hold the store lock
         */
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            int index = Integer.parseInt(args[1]);
            var gate = gate(root, index % 2 == 1);
            queue(gate, root, index);
            Files.createFile(root.resolve("ready-" + index));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(root.resolve("save"))) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Parent did not release the store writers");
                }
                Thread.sleep(10);
            }
            try (FileChannel probeChannel = FileChannel.open(root.resolve("plugin-approvals.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock probe = probeChannel.tryLock()) {
                if (probe != null) {
                    throw new IllegalStateException("Parent must hold the shared OS store lock");
                }
            }
            Files.createFile(root.resolve("attempt-" + index));
            gate.flushPending();
            Files.createFile(root.resolve("saved-" + index));
        }
    }

    /**
     * Independent process that holds the operating-system store lock until released.
     */
    public static final class LockHolder {

        private LockHolder() {
        }

        /**
         * Acquires the shared OS store lock, signals readiness, and holds it until the parent releases it.
         *
         * @param args store directory
         * @throws IllegalStateException if the lock is invalid or the parent misses the release deadline
         * @throws Exception if locking or coordination fails
         */
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            try (FileChannel channel = FileChannel.open(root.resolve("plugin-approvals.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock lock = channel.lock()) {
                if (!lock.isValid()) {
                    throw new IllegalStateException("Failed to acquire the shared OS store lock");
                }
                Files.createFile(root.resolve("ready-1"));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!Files.exists(root.resolve("release-lock"))) {
                    if (System.nanoTime() >= deadline) {
                        throw new IllegalStateException("Parent did not release the lock holder");
                    }
                    Thread.sleep(10);
                }
            }
        }
    }
}
