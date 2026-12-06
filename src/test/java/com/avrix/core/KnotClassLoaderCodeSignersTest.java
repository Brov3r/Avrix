package com.avrix.core;

import test.support.AvrixTestFixtures;
import test.support.ProbeClass;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification that classes loaded by {@link KnotClassLoader} lose JAR code signers in their protection domain.
 */
@DisplayName("KnotClassLoader signed JAR protection domain")
class KnotClassLoaderCodeSignersTest {

    private static final String PASSWORD = "changeit";
    private static final String ALIAS = "avrixverify";
    private static final String PROBE_RESOURCE = ProbeClass.class.getName().replace('.', '/') + ".class";

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("KnotClassLoader preserves code signers like a standard URLClassLoader")
    void knotClassLoaderPreservesCodeSigners() throws Exception {
        Path keytool = findJdkTool("keytool");
        Path jarsigner = findJdkTool("jarsigner");
        Assumptions.assumeTrue(keytool != null && jarsigner != null, "JDK signing tools are unavailable");

        Path jar = tempDir.resolve("signed-probe.jar");
        AvrixTestFixtures.writeJar(jar, Map.of(PROBE_RESOURCE, AvrixTestFixtures.classBytes(ProbeClass.class)));

        Path keystore = tempDir.resolve("keystore.p12");
        runTool(keytool, List.of(
                "-genkeypair",
                "-alias", ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "365",
                "-dname", "CN=Avrix Verify",
                "-keystore", keystore.toString(),
                "-storetype", "PKCS12",
                "-storepass", PASSWORD,
                "-keypass", PASSWORD
        ));
        runTool(jarsigner, List.of(
                "-keystore", keystore.toString(),
                "-storepass", PASSWORD,
                "-keypass", PASSWORD,
                "-sigalg", "SHA256withRSA",
                "-digestalg", "SHA-256",
                jar.toString(),
                ALIAS
        ));

        Certificate[] entryCertificates;
        try (JarFile signedJar = new JarFile(jar.toFile(), true)) {
            JarEntry entry = signedJar.getJarEntry(PROBE_RESOURCE);
            try (InputStream input = signedJar.getInputStream(entry)) {
                input.readAllBytes();
            }
            entryCertificates = entry.getCertificates();
        }
        assertThat(entryCertificates).as("JAR entry certificates").isNotEmpty();

        CodeSigner[] knotSigners;
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> loaded = loader.loadClass(ProbeClass.class.getName());
            CodeSource source = loaded.getProtectionDomain().getCodeSource();
            assertThat(source).isNotNull();
            knotSigners = source.getCodeSigners();
        }
        assertThat(knotSigners).as("KnotClassLoader code signers").isNotNull().isNotEmpty();

        CodeSigner[] standardSigners;
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> loaded = loader.loadClass(ProbeClass.class.getName());
            CodeSource source = loaded.getProtectionDomain().getCodeSource();
            assertThat(source).isNotNull();
            standardSigners = source.getCodeSigners();
        }
        assertThat(standardSigners).as("standard URLClassLoader code signers").isNotEmpty();
    }

    private static Path findJdkTool(String name) {
        String executable = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")
                ? name + ".exe"
                : name;
        Path path = Path.of(System.getProperty("java.home"), "bin", executable);
        return Files.isRegularFile(path) ? path : null;
    }

    private static void runTool(Path tool, List<String> arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(tool.toString());
        command.addAll(arguments);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Timed out: " + command + System.lineSeparator() + output);
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("Tool failed: " + command + System.lineSeparator() + output);
        }
    }
}
