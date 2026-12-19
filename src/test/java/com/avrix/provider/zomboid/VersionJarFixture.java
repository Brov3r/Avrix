package com.avrix.provider.zomboid;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * Builds synthetic Project Zomboid version classes for resolver tests.
 */
final class VersionJarFixture {

    private static final Handle STRING_CONCAT_BOOTSTRAP = new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/StringConcatFactory",
            "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            false
    );

    private VersionJarFixture() {
    }

    /**
     * Creates a synthetic {@code projectzomboid.jar} using the provided version components.
     *
     * @param directory directory that receives the archive
     * @param major     major version
     * @param minor     minor version
     * @param suffix    version suffix appended after the minor component
     * @param patch     patch/build component
     * @param revision  Git revision
     * @return path to the generated archive
     * @throws IOException if the archive cannot be written
     */
    static Path createGameArchive(
            Path directory,
            int major,
            int minor,
            String suffix,
            int patch,
            String revision
    ) throws IOException {
        return writeArchive(directory, createCoreClass(major, minor, suffix, patch), revision);
    }

    /**
     * Creates a synthetic {@code projectzomboid.jar} with the patched
     * {@code GameVersion(int, int, int, String)} constructor format.
     *
     * @param directory directory that receives the archive
     * @param major     major version
     * @param minor     minor version
     * @param patch     patch component passed to the patched constructor
     * @param suffix    version suffix appended after the minor component
     * @param legacyPatch patch value exposed by the legacy recipe and buildVersion
     * @param revision  Git revision
     * @return path to the generated archive
     * @throws IOException if the archive cannot be written
     */
    static Path createPatchedGameArchive(
            Path directory,
            int major,
            int minor,
            int patch,
            String suffix,
            int legacyPatch,
            String revision
    ) throws IOException {
        return writeArchive(
                directory,
                createPatchedCoreClass(major, minor, patch, suffix, legacyPatch),
                revision
        );
    }

    private static Path writeArchive(Path directory, byte[] coreClass, String revision) throws IOException {
        Path archive = directory.resolve("projectzomboid.jar");
        try (OutputStream outputStream = Files.newOutputStream(archive);
                JarOutputStream jarOutputStream = new JarOutputStream(outputStream)) {
            jarOutputStream.putNextEntry(new JarEntry("zombie/core/Core.class"));
            jarOutputStream.write(coreClass);
            jarOutputStream.closeEntry();

            jarOutputStream.putNextEntry(new JarEntry("zombie/GitVersion.class"));
            jarOutputStream.write(createGitVersionClass(revision));
            jarOutputStream.closeEntry();
        }
        return archive;
    }

    /**
     * Builds a game archive with independent version accessors and a caller-defined static initializer.
     *
     * @param directory destination directory for the synthetic archive
     * @param getterField field returned by {@code getGameVersion()}, or {@code null} to omit the method
     * @param numberField field read by {@code getVersionNumber()}, or {@code null} to omit the method
     * @param assignments instructions that initialize the version fields before the final return
     * @return path to the generated archive
     * @throws IOException if the archive cannot be written
     */
    static Path createVersionLayout(Path directory, String getterField, String numberField,
            Consumer<MethodVisitor> assignments) throws IOException {
        ClassWriter writer = createCoreWriter(8);
        addGameVersionField(writer, "gameVersion");
        addGameVersionField(writer, "breakModGameVersion");
        addGameVersionField(writer, "release");
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        init.visitCode();
        assignments.accept(init);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        if (getterField != null) {
            addVersionGetter(writer, "getGameVersion", getterField, false);
        }
        if (numberField != null) {
            addVersionGetter(writer, "getVersionNumber", numberField, true);
        }
        writer.visitEnd();
        return writeArchive(directory, writer.toByteArray(), "abcdef1234");
    }

    private static void addVersionGetter(ClassWriter writer, String name, String field, boolean asString) {
        String descriptor = asString ? "()Ljava/lang/String;" : "()Lzombie/core/GameVersion;";
        MethodVisitor getter = writer.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
        getter.visitCode();
        getter.visitFieldInsn(Opcodes.GETSTATIC, "zombie/core/Core", field, "Lzombie/core/GameVersion;");
        if (asString) {
            getter.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "zombie/core/GameVersion", "toString",
                    "()Ljava/lang/String;", false);
        }
        getter.visitInsn(Opcodes.ARETURN);
        getter.visitMaxs(0, 0);
        getter.visitEnd();
    }

    private static byte[] createCoreClass(int major, int minor, String suffix, int patch) {
        ClassWriter writer = createCoreWriter(patch);
        addGameVersionField(writer, "gameVersion");

        MethodVisitor classInitializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        classInitializer.visitCode();
        classInitializer.visitTypeInsn(Opcodes.NEW, "zombie/core/GameVersion");
        classInitializer.visitInsn(Opcodes.DUP);
        classInitializer.visitLdcInsn(major);
        classInitializer.visitLdcInsn(minor);
        classInitializer.visitLdcInsn(suffix);
        classInitializer.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "zombie/core/GameVersion",
                "<init>",
                "(IILjava/lang/String;)V",
                false
        );
        classInitializer.visitFieldInsn(
                Opcodes.PUTSTATIC,
                "zombie/core/Core",
                "gameVersion",
                "Lzombie/core/GameVersion;"
        );
        classInitializer.visitInsn(Opcodes.RETURN);
        classInitializer.visitMaxs(0, 0);
        classInitializer.visitEnd();

        addGameAndBuildVersionMethod(writer, patch);

        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] createPatchedCoreClass(
            int major,
            int minor,
            int patch,
            String suffix,
            int legacyPatch
    ) {
        ClassWriter writer = createCoreWriter(legacyPatch);
        addGameVersionField(writer, "gameVersion");
        addGameVersionField(writer, "breakModGameVersion");

        MethodVisitor classInitializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        classInitializer.visitCode();
        assignVersion(classInitializer, "gameVersion", major, minor, patch, suffix);
        assignVersion(classInitializer, "breakModGameVersion", major, 0, 0, "");
        classInitializer.visitInsn(Opcodes.RETURN);
        classInitializer.visitMaxs(0, 0);
        classInitializer.visitEnd();

        addGameAndBuildVersionMethod(writer, legacyPatch);

        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * Emits a direct assignment using the four-argument game version constructor.
     *
     * @param init visitor for the static initializer
     * @param field static version field to populate
     * @param major game build number
     * @param minor release number within the build
     * @param patch patch number passed to the constructor
     * @param suffix qualifier appended to the minor component in the raw version
     */
    static void assignVersion(MethodVisitor init, String field, int major, int minor, int patch, String suffix) {
        init.visitTypeInsn(Opcodes.NEW, "zombie/core/GameVersion");
        init.visitInsn(Opcodes.DUP);
        init.visitLdcInsn(major);
        init.visitLdcInsn(minor);
        init.visitLdcInsn(patch);
        init.visitLdcInsn(suffix);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "zombie/core/GameVersion", "<init>", "(IIILjava/lang/String;)V",
                false);
        init.visitFieldInsn(Opcodes.PUTSTATIC, "zombie/core/Core", field, "Lzombie/core/GameVersion;");
    }

    private static ClassWriter createCoreWriter(int buildVersion) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                "zombie/core/Core",
                null,
                "java/lang/Object",
                null
        );

        FieldVisitor buildVersionField = writer.visitField(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "buildVersion",
                "I",
                null,
                buildVersion
        );
        buildVersionField.visitEnd();
        return writer;
    }

    private static void addGameVersionField(ClassWriter writer, String fieldName) {
        FieldVisitor gameVersion = writer.visitField(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                fieldName,
                "Lzombie/core/GameVersion;",
                null,
                null
        );
        gameVersion.visitEnd();
    }

    private static void addGameAndBuildVersionMethod(ClassWriter writer, int patch) {
        MethodVisitor gameAndBuildVersion = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "getGameAndBuildVersion",
                "()Ljava/lang/String;",
                null,
                null
        );
        gameAndBuildVersion.visitCode();
        gameAndBuildVersion.visitInvokeDynamicInsn(
                "makeConcatWithConstants",
                "()Ljava/lang/String;",
                STRING_CONCAT_BOOTSTRAP,
                "\u0001." + patch
        );
        gameAndBuildVersion.visitInsn(Opcodes.ARETURN);
        gameAndBuildVersion.visitMaxs(0, 0);
        gameAndBuildVersion.visitEnd();
    }

    private static byte[] createGitVersionClass(String revision) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                "zombie/GitVersion",
                null,
                "java/lang/Object",
                null
        );

        FieldVisitor revisionField = writer.visitField(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "REVISION",
                "Ljava/lang/String;",
                null,
                revision
        );
        revisionField.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }
}
