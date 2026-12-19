package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.LoaderConfig;
import com.avrix.core.Metadata;
import com.avrix.core.MixinRegistrar;
import com.avrix.provider.DefaultLoaderProvider;
import com.avrix.utils.Constants;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import test.loader.TestGameProvider;
import test.support.AvrixTestFixtures;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Builds valid, isolated archives for runtime-registry and attachment regression tests.
 */
final class PluginManagerRegressionFixtures {
    private PluginManagerRegressionFixtures() {
    }

    static Metadata.Builder metadata(String id, String version) {
        return new Metadata.Builder().id(id).name("Shared display name").version(version)
                .environment(Environment.BOTH);
    }

    static Path jar(Path path, String id, String version, String declarations, Map<String, byte[]> classes)
            throws IOException {
        Files.createDirectories(path.getParent());
        Map<String, byte[]> entries = new LinkedHashMap<>(classes);
        String manifest = AvrixTestFixtures.manifest(id, version)
                .replace("name: " + id, "name: Shared display name") + declarations;
        entries.put(Constants.METADATA_NAME, manifest.getBytes(StandardCharsets.UTF_8));
        AvrixTestFixtures.writeJar(path, entries);
        return path;
    }

    static void writeStoredJar(Path path, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(path.getParent());
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path))) {
            for (var item : entries.entrySet()) {
                byte[] bytes = item.getValue();
                CRC32 checksum = new CRC32();
                checksum.update(bytes);
                JarEntry entry = new JarEntry(item.getKey());
                entry.setTime(0);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytes.length);
                entry.setCompressedSize(bytes.length);
                entry.setCrc(checksum.getValue());
                output.putNextEntry(entry);
                output.write(bytes);
                output.closeEntry();
            }
        }
    }

    /**
     * Replaces a stored resource while proving that only content, not size or mtime, can reveal the replacement.
     *
     * @param path existing fixture archive written with fixed timestamps and stored entries
     * @param resource entry whose equal-length payload must change
     * @param replacement replacement UTF-8 payload
     * @throws IOException if the archive cannot be rewritten or its timestamp restored
     */
    static void replaceStoredResource(Path path, String resource, String replacement) throws IOException {
        long size = Files.size(path);
        FileTime modified = Files.getLastModifiedTime(path);
        byte[] before = Files.readAllBytes(path);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (JarFile jar = new JarFile(path.toFile(), false)) {
            var enumeration = jar.entries();
            while (enumeration.hasMoreElements()) {
                JarEntry entry = enumeration.nextElement();
                try (var input = jar.getInputStream(entry)) {
                    entries.put(entry.getName(), input.readAllBytes());
                }
            }
        }
        byte[] bytes = replacement.getBytes(StandardCharsets.UTF_8);
        assertThat(entries).containsKey(resource);
        assertThat(entries.get(resource)).hasSameSizeAs(bytes).isNotEqualTo(bytes);
        entries.put(resource, bytes);
        writeStoredJar(path, entries);
        Files.setLastModifiedTime(path, modified);
        assertThat(Files.size(path)).isEqualTo(size);
        assertThat(Files.getLastModifiedTime(path)).isEqualTo(modified);
        assertThat(Files.readAllBytes(path)).isNotEqualTo(before);
    }

    static void awaitBlockedOn(Future<?> pending, Thread contender, Thread owner) {
        var threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!pending.isDone()) {
            ThreadInfo info = threads.getThreadInfo(contender.threadId(), 32);
            if (info != null && (isBlockedOnOwner(info, owner) || isWaitingInOwnershipAcquire(info))) {
                break;
            }
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Contender did not block on the suspended owner");
            }
            Thread.onSpinWait();
        }
        assertThat(pending.isDone()).as("contender must wait for the suspended owner").isFalse();
    }

    static void awaitCompletionOrBlockedOn(Future<?> pending, Thread contender, Thread owner) {
        var threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!pending.isDone()) {
            ThreadInfo info = threads.getThreadInfo(contender.threadId());
            if (info != null && isBlockedOnOwner(info, owner)) {
                return;
            }
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Contender did not block on the suspended owner");
            }
            Thread.onSpinWait();
        }
    }

    private static boolean isBlockedOnOwner(ThreadInfo info, Thread owner) {
        return info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == owner.threadId();
    }

    private static boolean isWaitingInOwnershipAcquire(ThreadInfo info) {
        if (info.getThreadState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement element : info.getStackTrace()) {
            if ("acquirePluginOwnership".equals(element.getMethodName())
                    && DefaultPluginManager.class.getName().equals(element.getClassName())) {
                return true;
            }
        }
        return false;
    }

    static ExecutorService executor(int threads) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().factory()) {
            /**
             * Interrupts unfinished fixture tasks and bounds cleanup even when a concurrency regression deadlocks.
             *
             * @throws AssertionError if workers do not terminate before the deadline or cleanup is interrupted
             */
            @Override
            public void close() {
                shutdownNow();
                try {
                    if (!awaitTermination(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Fixture executor did not terminate");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Fixture executor cleanup interrupted", exception);
                }
            }
        };
    }

    static byte[] marker(String value) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "regression/Shared", null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "marker", "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    static byte[] failingEntrypoint() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "regression/Failure", null, "java/lang/Object",
                new String[]{"com/avrix/plugins/Plugin"});
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        MethodVisitor initialize = writer.visitMethod(Opcodes.ACC_PUBLIC, "onInitialize",
                "(Lcom/avrix/plugins/PluginData;)V", null, null);
        initialize.visitCode();
        initialize.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        initialize.visitInsn(Opcodes.DUP);
        initialize.visitLdcInsn("Regression initialization failed");
        initialize.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>",
                "(Ljava/lang/String;)V", false);
        initialize.visitInsn(Opcodes.ATHROW);
        initialize.visitMaxs(3, 2);
        initialize.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    static String marker(KnotClassLoader loader) throws ReflectiveOperationException {
        return (String) loader.loadClass("regression.Shared").getMethod("marker").invoke(null);
    }

    static Session session(Path root, boolean strict) {
        return new Session(root, strict, new KnotClassLoader(new URL[0],
                PluginManagerRegressionFixtures.class.getClassLoader()), name -> {});
    }

    /**
     * Owns a manager and its classloader without launching the fixture game provider.
     */
    static final class Session implements AutoCloseable {
        private final Path directory;
        private final KnotClassLoader loader;
        private final DefaultPluginManager manager;

        Session(Path root, boolean strict, KnotClassLoader loader, MixinRegistrar registrar) {
            directory = root.resolve("plugins");
            this.loader = loader;
            LoaderConfig config = LoaderConfig.defaults().withPluginsDirectory(directory)
                    .withEnvironment(Environment.BOTH).withStrict(strict);
            manager = new DefaultPluginManager(config, loader, new TestGameProvider(), new DefaultLoaderProvider(),
                    registrar, new PluginScanner(config), new PluginManifestParser());
            manager.init();
        }

        /**
         * Returns the plugins directory resolved from the fixture root.
         *
         * @return plugins directory used by the session manager
         */
        Path directory() {
            return directory;
        }

        /**
         * Returns the classloader whose classpath this session controls.
         *
         * @return classloader used by the session manager
         */
        KnotClassLoader loader() {
            return loader;
        }

        /**
         * Returns the initialized plugin manager under test.
         *
         * @return manager initialized for this session
         */
        DefaultPluginManager manager() {
            return manager;
        }

        /**
         * Stops plugin handlers before releasing the classpath owned by this fixture.
         *
         * @throws IOException if the classloader cannot release its archives
         */
        @Override
        public void close() throws IOException {
            try {
                manager.close();
            } finally {
                loader.close();
            }
        }
    }
}
