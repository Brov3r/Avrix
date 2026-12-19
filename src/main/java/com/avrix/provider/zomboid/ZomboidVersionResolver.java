package com.avrix.provider.zomboid;

import com.avrix.provider.GameVersionInfo;
import com.avrix.utils.FatalErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.attribute.ConstantValueAttribute;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves Project Zomboid versions from game class bytecode without loading or initializing game classes.
 * The version accessors identify the game version field when the class also declares a mod compatibility
 * version. If no accessor identifies a field, the resolver looks for {@code gameVersion}.
 * Conflicting or unsupported assignments yield {@link GameVersionInfo#fallback()}.
 * An unreadable Git revision leaves the numeric version intact.
 */
public final class ZomboidVersionResolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZomboidVersionResolver.class);

    private static final String CORE_CLASS = "zombie/core/Core.class";
    private static final String GIT_VERSION_CLASS = "zombie/GitVersion.class";
    private static final String GAME_VERSION_CLASS = "zombie/core/GameVersion";
    private static final String GAME_VERSION_TYPE = "L" + GAME_VERSION_CLASS + ";";
    private static final String GAME_AND_BUILD_VERSION_METHOD = "getGameAndBuildVersion";
    private static final String BUILD_VERSION_FIELD = "buildVersion";
    private static final String REVISION_FIELD = "REVISION";

    private static final Pattern NORMALIZED_VERSION_PATTERN =
            Pattern.compile("^(\\d+)\\.(\\d+)(?:[+-][^.]*)?\\.(\\d+)");
    private static final Pattern PATCH_RECIPE_PATTERN = Pattern.compile("^\\.(\\d+)");
    private static final Pattern VERSION_LITERAL =
            Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)([A-Za-z_+-][A-Za-z0-9_+.-]*)?");
    private static final Pattern HEX_REVISION_PATTERN = Pattern.compile("^[0-9a-fA-F]{7,40}$");

    /**
     * Constructs a new version resolver.
     */
    public ZomboidVersionResolver() {
    }

    /**
     * Resolves the raw game version from the classloader-provided game classes.
     * <p>
     * This method reads class resources only; it never loads or initializes game classes.
     *
     * @param targetLoader classloader providing game resources, or {@code null} for the fallback version
     * @return raw version string, or {@code 0.0.0} when version data is unavailable
     */
    public String resolveRawVersion(ClassLoader targetLoader) {
        return resolve(targetLoader).raw();
    }

    /**
     * Resolves structured version information from a Project Zomboid game archive.
     *
     * @param gameArchive path to {@code projectzomboid.jar}, or {@code null} if unavailable
     * @return the game version, or {@link GameVersionInfo#fallback()} for missing, unreadable or ambiguous data
     */
    public GameVersionInfo resolve(Path gameArchive) {
        if (gameArchive == null || !Files.isRegularFile(gameArchive)) {
            LOGGER.warn("Project Zomboid game archive not found: [{}]", gameArchive);
            return GameVersionInfo.fallback();
        }

        try (JarFile jarFile = new JarFile(gameArchive.toFile(), false)) {
            byte[] coreBytes = readEntry(jarFile, CORE_CLASS);
            return resolveFromBytes(coreBytes, () -> readEntry(jarFile, GIT_VERSION_CLASS));
        } catch (IOException e) {
            LOGGER.warn("Failed to read Project Zomboid version from [{}]", gameArchive, e);
            return GameVersionInfo.fallback();
        }
    }

    /**
     * Resolves structured version information from a classloader without loading game classes.
     *
     * @param targetLoader classloader providing game resources, or {@code null} for the fallback version
     * @return the game version, or {@link GameVersionInfo#fallback()} for missing, unreadable or ambiguous data
     */
    public GameVersionInfo resolve(ClassLoader targetLoader) {
        if (targetLoader == null) {
            return GameVersionInfo.fallback();
        }

        try {
            URL coreResource = targetLoader.getResource(CORE_CLASS);
            if (coreResource != null && "jar".equalsIgnoreCase(coreResource.getProtocol())) {
                JarURLConnection connection = (JarURLConnection) coreResource.openConnection();
                connection.setUseCaches(false);
                URL jarFileUrl = connection.getJarFileURL();
                if (jarFileUrl != null) {
                    return resolve(Paths.get(jarFileUrl.toURI()));
                }
            }

            byte[] coreBytes = readResource(targetLoader, CORE_CLASS);
            return resolveFromBytes(coreBytes, () -> readResourceBytes(targetLoader, GIT_VERSION_CLASS));
        } catch (Exception e) {
            LOGGER.debug("Failed to resolve Project Zomboid version from classloader", e);
            return GameVersionInfo.fallback();
        }
    }

    /**
     * Normalizes a raw game version into a three-component SemVer-like string.
     *
     * @param rawVersion raw version string
     * @return normalized version, or {@code 0.0.0} when the raw value cannot be parsed
     */
    public String resolveNormalizedVersion(String rawVersion) {
        Matcher matcher = NORMALIZED_VERSION_PATTERN.matcher(rawVersion == null ? "" : rawVersion);
        if (matcher.find()) {
            return matcher.group(1) + "." + matcher.group(2) + "." + matcher.group(3);
        }

        LOGGER.warn("Unable to parse semantic version from raw string '{}'. Fallback to '0.0.0'", rawVersion);
        return "0.0.0";
    }

    private static GameVersionInfo resolveFromBytes(byte[] coreBytes, Callable<byte[]> gitVersionReader) {
        if (coreBytes == null) {
            LOGGER.warn("Project Zomboid Core class is unavailable");
            return GameVersionInfo.fallback();
        }

        try {
            ClassModel core = ClassFile.of(ClassFile.DebugElementsOption.DROP_DEBUG,
                    ClassFile.LineNumbersOption.DROP_LINE_NUMBERS).parse(coreBytes);
            GameVersionData gameVersion = readGameVersion(core);
            if (gameVersion == null) {
                LOGGER.warn("Cannot identify an unambiguous Project Zomboid version in Core; using 0.0.0");
                return GameVersionInfo.fallback();
            }
            int patch = readPatch(core, gameVersion.patch());
            String revision = parseRevision(gitVersionReader);

            String suffix = gameVersion.suffix();
            String raw = gameVersion.major() + "." + gameVersion.minor() + suffix + "." + patch;
            if (!revision.isBlank()) {
                raw += " " + revision;
            }
            String normalized = gameVersion.major() + "." + gameVersion.minor() + "." + patch;
            return new GameVersionInfo(
                    gameVersion.major(),
                    gameVersion.minor(),
                    patch,
                    suffix,
                    revision,
                    raw,
                    normalized
            );
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.warn("Failed to parse Project Zomboid version bytecode", throwable);
            return GameVersionInfo.fallback();
        }
    }

    /**
     * Identifies the single assignment to the runtime version field without relying on declaration order.
     *
     * @param core parsed game core class
     * @return literal version components, or {@code null} if the field or its value cannot be identified safely
     */
    private static GameVersionData readGameVersion(ClassModel core) {
        // Core also constructs a mod compatibility version. Its position in <clinit> is not significant.
        Set<String> fields = new HashSet<>();
        MethodModel initializer = null;
        for (MethodModel method : core.methods()) {
            String name = method.methodName().stringValue();
            if ("<clinit>".equals(name)) {
                initializer = method;
            } else if (("getGameVersion".equals(name) || "getVersionNumber".equals(name))
                    && method.methodTypeSymbol().parameterCount() == 0 && method.code().isPresent()) {
                for (CodeElement element : method.code().orElseThrow()) {
                    if (element instanceof FieldInstruction field && field.opcode() == Opcode.GETSTATIC
                            && isVersionField(core, field)) {
                        fields.add(field.name().stringValue());
                    }
                }
            }
        }
        if (initializer == null || initializer.code().isEmpty() || fields.size() > 1) {
            return null;
        }

        String target = fields.isEmpty() ? "gameVersion" : fields.iterator().next();
        CodeModel body = initializer.code().orElseThrow();
        List<CodeElement> code = body.elementList();
        // Without stack maps, branch targets may be absent from the element list. A merged value
        // would then look like an unconditional assignment of the last branch's literal.
        if (body.findAttribute(Attributes.stackMapTable()).isEmpty()
                && code.stream().anyMatch(element -> element instanceof BranchInstruction
                        || element instanceof LookupSwitchInstruction || element instanceof TableSwitchInstruction)) {
            return null;
        }
        int assignment = -1;
        for (int i = 0; i < code.size(); i++) {
            if (code.get(i) instanceof FieldInstruction field && field.opcode() == Opcode.PUTSTATIC
                    && isVersionField(core, field) && target.equals(field.name().stringValue())) {
                if (assignment >= 0) {
                    return null;
                }
                assignment = i;
            }
        }
        return readVersionValue(code, assignment);
    }

    private static boolean isVersionField(ClassModel core, FieldInstruction field) {
        return field.owner().equals(core.thisClass()) && GAME_VERSION_TYPE.equals(field.type().stringValue());
    }

    /**
     * Reads direct constructor arguments or a literal passed to {@code GameVersion.parse(String)}.
     *
     * @param code static initializer elements including control flow labels
     * @param assignment index of the field write, or {@code -1} when absent
     * @return the recognized value, or {@code null} for an absent or unsupported expression
     */
    private static GameVersionData readVersionValue(List<CodeElement> code, int assignment) {
        if (assignment < 2 || !(code.get(assignment - 1) instanceof InvokeInstruction call)
                || !GAME_VERSION_CLASS.equals(call.owner().asInternalName())) {
            return null;
        }
        String descriptor = call.type().stringValue();
        if (call.opcode() == Opcode.INVOKESTATIC && "parse".equals(call.name().stringValue())
                && ("(Ljava/lang/String;)" + GAME_VERSION_TYPE).equals(descriptor)
                && constant(code.get(assignment - 2)) instanceof String literal) {
            Matcher match = VERSION_LITERAL.matcher(literal);
            if (match.matches()) {
                return new GameVersionData(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                        match.group(4) == null ? "" : match.group(4), Integer.parseInt(match.group(3)));
            }
            return null;
        }

        // Only accept direct literal arguments. Computed expressions can contain unrelated constants.
        int first = assignment - 1 - call.typeSymbol().parameterCount();
        if (call.opcode() != Opcode.INVOKESPECIAL || !"<init>".equals(call.name().stringValue())
                || first < 2 || !(code.get(first - 2) instanceof NewObjectInstruction allocation)
                || !allocation.className().equals(call.owner())
                || !(code.get(first - 1) instanceof Instruction dup) || dup.opcode() != Opcode.DUP
                || !(constant(code.get(first)) instanceof Integer major)
                || !(constant(code.get(first + 1)) instanceof Integer minor) || major < 0 || minor < 0) {
            return null;
        }
        return switch (descriptor) {
            case "(IILjava/lang/String;)V" -> constant(code.get(first + 2)) instanceof String suffix
                    ? new GameVersionData(major, minor, suffix, null) : null;
            case "(IIILjava/lang/String;)V" -> constant(code.get(first + 2)) instanceof Integer patch && patch >= 0
                    && constant(code.get(first + 3)) instanceof String suffix
                    ? new GameVersionData(major, minor, suffix, patch) : null;
            default -> null;
        };
    }

    private static Object constant(CodeElement instruction) {
        return instruction instanceof ConstantInstruction literal ? literal.constantValue() : null;
    }

    private static int readPatch(ClassModel core, Integer constructorPatch) {
        if (constructorPatch != null) {
            return constructorPatch;
        }

        Integer recipePatch = readPatchFromGameAndBuildVersion(core);
        Integer buildVersion = readIntField(core, BUILD_VERSION_FIELD);

        if (recipePatch != null && buildVersion != null && !recipePatch.equals(buildVersion)) {
            LOGGER.warn(
                    "Project Zomboid patch mismatch: getGameAndBuildVersion={}, buildVersion={}. Using recipe value.",
                    recipePatch,
                    buildVersion
            );
        }
        if (recipePatch != null) {
            return recipePatch;
        }
        if (buildVersion != null) {
            return buildVersion;
        }
        return 0;
    }

    private static Integer readPatchFromGameAndBuildVersion(ClassModel core) {
        Optional<MethodModel> method = core.methods().stream()
                .filter(candidate -> GAME_AND_BUILD_VERSION_METHOD.equals(candidate.methodName().stringValue()))
                .findFirst();
        if (method.isEmpty() || method.get().code().isEmpty()) {
            return null;
        }

        for (CodeElement element : method.get().code().orElseThrow()) {
            if (!(element instanceof InvokeDynamicInstruction invokeDynamic)) {
                continue;
            }
            for (Object argument : invokeDynamic.bootstrapArgs()) {
                if (argument instanceof String recipe) {
                    Integer patch = parsePatchRecipe(recipe);
                    if (patch != null) {
                        return patch;
                    }
                }
            }
        }
        return null;
    }

    private static Integer parsePatchRecipe(String recipe) {
        int placeholder = recipe.indexOf('\u0001');
        if (placeholder < 0) {
            return null;
        }

        Matcher matcher = PATCH_RECIPE_PATTERN.matcher(recipe.substring(placeholder + 1));
        if (!matcher.find()) {
            return null;
        }
        return Integer.parseInt(matcher.group(1));
    }

    private static Integer readIntField(ClassModel model, String fieldName) {
        for (FieldModel field : model.fields()) {
            if (!fieldName.equals(field.fieldName().stringValue())) {
                continue;
            }

            Optional<ConstantValueAttribute> constantValue = field.findAttribute(Attributes.constantValue());
            if (constantValue.isPresent()) {
                Object value = constantValue.get().constant().constantValue();
                if (value instanceof Integer integer) {
                    return integer;
                }
            }
        }
        return null;
    }

    private static String parseRevision(Callable<byte[]> gitVersionReader) {
        try {
            byte[] gitVersionBytes = gitVersionReader.call();
            return gitVersionBytes == null ? "" : readRevision(ClassFile.of().parse(gitVersionBytes));
        } catch (Throwable throwable) {
            FatalErrors.rethrowIfFatal(throwable);
            LOGGER.warn(
                    "Failed to read or parse Project Zomboid Git revision; continuing without revision",
                    throwable
            );
            return "";
        }
    }

    private static String readRevision(ClassModel gitVersion) {
        for (FieldModel field : gitVersion.fields()) {
            if (!REVISION_FIELD.equals(field.fieldName().stringValue())) {
                continue;
            }

            Optional<ConstantValueAttribute> constantValue = field.findAttribute(Attributes.constantValue());
            if (constantValue.isPresent()) {
                Object value = constantValue.get().constant().constantValue();
                if (value instanceof String revision && !revision.isBlank()) {
                    return revision.trim();
                }
            }
        }

        for (PoolEntry poolEntry : gitVersion.constantPool()) {
            if (poolEntry instanceof Utf8Entry utf8Entry) {
                String value = utf8Entry.stringValue().trim();
                if (HEX_REVISION_PATTERN.matcher(value).matches()) {
                    return value;
                }
            }
        }
        return "";
    }

    private static byte[] readEntry(JarFile jarFile, String entryName) throws IOException {
        JarEntry entry = jarFile.getJarEntry(entryName);
        if (entry == null) {
            return null;
        }

        try (InputStream inputStream = jarFile.getInputStream(entry)) {
            return inputStream.readAllBytes();
        }
    }

    private static byte[] readResource(ClassLoader targetLoader, String resourceName) {
        try {
            return readResourceBytes(targetLoader, resourceName);
        } catch (IOException e) {
            LOGGER.debug("Failed to read class resource [{}] from classloader", resourceName, e);
            return null;
        }
    }

    private static byte[] readResourceBytes(ClassLoader targetLoader, String resourceName) throws IOException {
        try (InputStream inputStream = targetLoader.getResourceAsStream(resourceName)) {
            return inputStream == null ? null : inputStream.readAllBytes();
        }
    }

    private record GameVersionData(int major, int minor, String suffix, Integer patch) {
    }
}
