package com.avrix.core;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies the compatible generator hook and signed hosting-package identity.
 */
class KnotClassLoaderSyntheticPackageTest {

    @TempDir
    private Path directory;

    @Test
    void shouldKeepExistingTransformerLambdasCompatibleWithMissingClasses() throws Exception {
        ClassTransformer transformer = (name, bytes) -> {
            assertThat(bytes).isNotNull();
            return null;
        };
        assertThat(transformer.generateClass("loading.synthetic.Unknown")).isNull();
        try (KnotClassLoader loader = new KnotClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            loader.setClassTransformer(transformer);
            assertThatThrownBy(() -> loader.loadClass("loading.synthetic.Unknown"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPreserveHostingSignersAndRejectUnsignedArchiveClasses(boolean sealed) throws Exception {
        Path signed = jar("signed.jar", "loading.signed.Host", sealed);
        sign(signed);
        Path unsigned = jar("unsigned.jar", "loading.signed.Unsigned", false);
        byte[] helperBytes = fixture("loading.signed.Helper");
        try (KnotClassLoader loader = new KnotClassLoader(
                new URL[]{signed.toUri().toURL(), unsigned.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            loader.setClassTransformer(new ClassTransformer() {
                /**
                 * Leaves physical archive entries unchanged.
                 *
                 * @param className binary name of the archive class
                 * @param originalBytes verified archive bytes
                 * @return {@code null} because no transformation is needed
                 */
                @Override
                public byte[] transform(String className, byte[] originalBytes) {
                    return null;
                }

                /**
                 * Supplies the fixture's single registered helper.
                 *
                 * @param className binary name requested after a local miss
                 * @return helper bytes, or {@code null} for other names
                 */
                @Override
                public byte[] generateClass(String className) {
                    return className.equals("loading.signed.Helper") ? helperBytes : null;
                }
            });
            Class<?> host = loader.loadClass("loading.signed.Host");
            CodeSigner[] signers = host.getProtectionDomain().getCodeSource().getCodeSigners();
            assertThat(signers).isNotEmpty();
            Class<?> helper = loader.loadClass("loading.signed.Helper");
            assertThat(helper.getProtectionDomain().getCodeSource().getCodeSigners()).containsExactly(signers);
            assertThat(helper.getProtectionDomain().getCodeSource().getLocation())
                    .isEqualTo(signed.toUri().toURL());
            assertThat(helper.getPackage().isSealed()).isEqualTo(sealed);
            assertThat(loader.loadClass("loading.signed.Helper")).isSameAs(helper);
            assertThatThrownBy(() -> loader.loadClass("loading.signed.Unsigned"))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining(sealed ? "Sealing" : "signer");
        }
    }

    private Path jar(String file, String name, boolean sealed) throws Exception {
        Path path = directory.resolve(file);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Sealed", Boolean.toString(sealed));
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            output.putNextEntry(new JarEntry(name.replace('.', '/') + ".class"));
            output.write(fixture(name));
            output.closeEntry();
        }
        return path;
    }

    private void sign(Path jar) throws Exception {
        String suffix = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? ".exe" : "";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool" + suffix);
        Path jarsigner = Path.of(System.getProperty("java.home"), "bin", "jarsigner" + suffix);
        Assumptions.assumeTrue(Files.isRegularFile(keytool) && Files.isRegularFile(jarsigner),
                "JDK signing tools are required");
        Path keystore = directory.resolve("signing.p12");
        run(keytool, List.of("-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-dname", "CN=Avrix Synthetic Fixture", "-keystore", keystore.toString(),
                "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit"));
        run(jarsigner, List.of("-keystore", keystore.toString(), "-storepass", "changeit",
                "-sigalg", "SHA256withRSA", "-digestalg", "SHA-256", jar.toString(), "fixture"));
    }

    private void run(Path executable, List<String> arguments) throws Exception {
        LoadingTestProcesses.runTool(executable, arguments, directory);
    }

    private static byte[] fixture(String name) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }
}
