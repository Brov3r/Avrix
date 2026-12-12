package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies unavailable-archive declarations and safe annotation-derived display text.
 */
class MixinInspectionPresentationSafetyTest {
    @TempDir
    private Path directory;

    @Test
    void shouldRetainDeclarationsWhenArchiveCannotBeOpened() throws Exception {
        Path missing = directory.resolve("missing.jar");
        Path broken = Files.writeString(directory.resolve("broken.jar"), "not a zip");
        var declarations = List.of("example.FirstMixin", "example.SecondMixin");
        for (Path archive : List.of(missing, broken, directory)) {
            var result = MixinTargetInspector.inspect(archive, declarations);

            assertThat(result.mixinClasses()).as(archive.toString()).containsExactlyElementsOf(declarations);
            assertThat(result.targetClasses()).isEmpty();
            assertThat(result.issues()).singleElement().asString().contains("Cannot read plugin archive");
        }
    }

    @Test
    void shouldSanitizeTargetsFromBytecodeWithoutChangingEntryIdentity() throws Exception {
        String rawTarget = "zombie.\u202EHidden\u0000\nTarget";
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/DeclaredMixin", null, "java/lang/Object", null);
        var annotation = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
        var targets = annotation.visitArray("targets");
        targets.visit(null, rawTarget);
        targets.visitEnd();
        annotation.visitEnd();
        writer.visitEnd();
        Path archive = directory.resolve("targets.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry("example/DeclaredMixin.class"));
            output.write(writer.toByteArray());
            output.closeEntry();
        }
        var entry = new ZomboidApprovalEntry("raw\u202Emod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                archive, "a".repeat(64), 0L, 0L, "", List.of("example.DeclaredMixin"));

        var result = MixinTargetInspector.inspect(entry.jarPath(), entry.mixinClasses());

        assertThat(result.targetClasses()).containsExactly("zombie. Hidden Target");
        assertThat(result.issues()).isEmpty();
        assertThat(entry.modId()).isEqualTo("raw\u202Emod");
        assertThat(entry.mixinClasses()).containsExactly("example.DeclaredMixin");
    }

    @Test
    void shouldSanitizeDiagnosticCopiesAndPreserveSupplementaryCharacters() {
        var result = new MixinTargetInspector.Result(List.of("example.Mixin"),
                List.of("example.\u2066Target\u2069🌍"), List.of("Error\u001B\r\nmessage\u202E"));

        assertThat(result.targetClasses()).containsExactly("example. Target 🌍");
        assertThat(result.issues()).containsExactly("Error message");
    }
}
