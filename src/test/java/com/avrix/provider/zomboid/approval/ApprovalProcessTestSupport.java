package com.avrix.provider.zomboid.approval;

import java.io.File;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coordinates test-owned subprocess identities and bounded cleanup.
 */
final class ApprovalProcessTestSupport {
    private ApprovalProcessTestSupport() {
    }

    static String childClasspath() throws Exception {
        var paths = new LinkedHashSet<String>();
        paths.add(Path.of(ApprovalProcessTestSupport.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).toString());
        paths.add(Path.of(ZomboidSwingApprovalMain.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).toString());
        for (ClassLoader loader = ApprovalProcessTestSupport.class.getClassLoader(); loader != null;
                loader = loader.getParent()) {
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

    static void recordStarted(Path directory) throws IOException {
        Files.writeString(directory.resolve("child.pid"), Long.toString(ProcessHandle.current().pid()));
        Files.createFile(directory.resolve("child.ready"));
    }

    static void assertRecordedChildTerminated(Path directory) throws IOException {
        assertThat(directory.resolve("child.ready")).as("child reached the intended scenario").exists();
        long pid = Long.parseLong(Files.readString(directory.resolve("child.pid")));
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                .as("test child %s terminated before the frontend returned", pid).isFalse();
    }

    static void stopRecordedChild(Path directory) throws Exception {
        Path pidFile = directory.resolve("child.pid");
        if (Files.exists(directory.resolve("child.ready"))) {
            long pid = Long.parseLong(Files.readString(pidFile));
            var handle = ProcessHandle.of(pid);
            if (handle.isPresent() && handle.get().isAlive()) {
                assertThat(handle.get().parent().map(ProcessHandle::pid))
                        .as("only this test JVM's child may be stopped").contains(ProcessHandle.current().pid());
                boolean interrupted = Thread.interrupted();
                try {
                    handle.get().destroyForcibly();
                    handle.get().onExit().get(5, TimeUnit.SECONDS);
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    static void stop(Process child) throws Exception {
        boolean interrupted = Thread.interrupted();
        try (var stdin = child.getOutputStream();
                var stdout = child.getInputStream();
                var stderr = child.getErrorStream()) {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
            assertThat(child.waitFor(5, TimeUnit.SECONDS)).as("test child %s stopped", child.pid()).isTrue();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
