package com.avrix.mixin;

import com.avrix.core.ClassTransformer;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.MixinRegistrar;
import com.avrix.utils.FatalErrors;
import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException;
import org.spongepowered.asm.service.ISyntheticClassInfo;
import org.spongepowered.asm.util.Annotations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Instance-scoped mixin transformer for the Avrix loader.
 *
 * <p>Each registered mixin class receives a generated Mixin configuration that points to the class and its declared
 * targets. The configuration is served from memory by {@link MixinHostService}, so plugin metadata stays the single
 * source of truth and no {@code .mixins.json} resources are required.
 */
public final class MixinTransformer implements ClassTransformer, MixinRegistrar {

    private static final Logger LOGGER = LoggerFactory.getLogger(MixinTransformer.class);
    private static final Object BOOTSTRAP_LOCK = new Object();
    private static final AtomicLong CONFIG_SEQUENCE = new AtomicLong();
    private static final int BASE_PRIORITY = 1000;

    private static boolean bootstrapped;

    private final boolean strict;
    private final CompositeClassProvider classProvider;
    private final IMixinTransformer transformer;
    private final MixinEnvironment environment;
    private final Set<String> registeredMixins = ConcurrentHashMap.newKeySet();
    private final Set<String> registeredMixinPackages = ConcurrentHashMap.newKeySet();
    private final Set<String> targetClasses = ConcurrentHashMap.newKeySet();
    // Package prefixes of registered targets, guarded by this transformer's monitor.
    private final Set<String> registeredTargetPackages = new HashSet<>();
    private final Set<String> nestHostTargets = ConcurrentHashMap.newKeySet();
    private final Set<String> accessorMixins = ConcurrentHashMap.newKeySet();
    private final Map<String, MixinDeclaration> validatedDeclarations = new HashMap<>();
    // Guarded by this transformer's monitor.
    private final Map<String, InvalidMixinException> failedTargets = new HashMap<>();
    private Field processorField;
    private Field transformedCountField;

    /**
     * Creates a lenient mixin transformer for the provided {@link KnotClassLoader}.
     *
     * @param knotClassLoader the flat classloader containing game classes, dependencies, and plugins
     * @throws NullPointerException if {@code knotClassLoader} is null
     */
    public MixinTransformer(KnotClassLoader knotClassLoader) {
        this(knotClassLoader, false);
    }

    /**
     * Creates a mixin transformer for the provided {@link KnotClassLoader}.
     *
     * <p>In lenient mode transformation failures cancel only the affected class and are logged. In strict mode
     * failures are propagated to the classloader so startup can be aborted by the existing {@code --strict}
     * handling.
     *
     * @param knotClassLoader the flat classloader containing game classes, dependencies, and plugins
     * @param strict          whether transformation failures should abort class loading
     * @throws NullPointerException  if {@code knotClassLoader} is null
     * @throws IllegalStateException if the Mixin transformer cannot be initialized
     */
    public MixinTransformer(KnotClassLoader knotClassLoader, boolean strict) {
        Objects.requireNonNull(knotClassLoader, "KnotClassLoader cannot be null");

        this.strict = strict;
        this.classProvider = MixinHostService.configure(knotClassLoader);
        initializeMixin();

        this.environment = MixinEnvironment.getCurrentEnvironment();
        Object activeTransformer = this.environment.getActiveTransformer();
        if (!(activeTransformer instanceof IMixinTransformer activeMixinTransformer)) {
            throw new IllegalStateException("Mixin transformer was not initialized by the host service");
        }
        this.transformer = activeMixinTransformer;

        LOGGER.info("Mixin environment initialized successfully (strict={}).", strict);
    }

    /**
     * Initializes the process-wide Mixin runtime once.
     *
     * <p>Mixin keeps global configuration state, so every transformer instance shares the same active transformer.
     * Instance-specific registrations are tracked separately for targets and loadable accessor interfaces.
     */
    private static void initializeMixin() {
        synchronized (BOOTSTRAP_LOCK) {
            if (!bootstrapped) {
                MixinBootstrap.init();
                bootstrapped = true;
            }
            MixinExtrasBootstrap.init();
        }
    }

    /**
     * Checks whether the class is a registered mixin target, a target's nest host, or an accessor interface.
     *
     * @param className binary name of the class being defined
     * @return {@code true} if Mixin may need to process this class
     */
    @Override
    public boolean shouldTransform(String className) {
        return className != null && (targetClasses.contains(className)
                || nestHostTargets.contains(className)
                || accessorMixins.contains(className));
    }

    /**
     * Transforms class bytecode using the active Mixin transformer.
     * <p>
     * Classes excluded by {@link #shouldTransform(String)} bypass the instance monitor.
     * Eligible transformations remain serialized because Mixin keeps process-wide transformer state.
     * In strict mode, a required mixin validation failure swallowed by Mixin during the call is rethrown after
     * Mixin finishes cleanup, and the affected target refuses subsequent transformations.
     *
     * @param className     binary name of the class
     * @param originalBytes original class bytes
     * @return transformed bytes, or {@code null} when no eligible transformation changes the class
     * @throws InvalidMixinException if a required mixin validation failure was swallowed during strict transformation
     */
    @Override
    public byte[] transform(String className, byte[] originalBytes) {
        if (originalBytes == null || !shouldTransform(className)) {
            return null;
        }

        try {
            byte[] transformed;
            if (strict) {
                transformed = transformStrict(className, originalBytes);
            } else {
                synchronized (this) {
                    transformed = transformer.transformClass(environment, className, originalBytes);
                }
            }
            return transformed == null || Arrays.equals(transformed, originalBytes) ? null : transformed;
        } catch (Throwable failure) {
            FatalErrors.rethrowIfFatal(failure);
            if (strict) {
                throw failure;
            }
            LOGGER.error("Failed to transform class [{}]; using original bytecode", className, failure);
            return null;
        }
    }

    /**
     * Runs a strict transformation while collecting and publishing validation failures swallowed by Mixin.
     *
     * @param className     binary name of the class
     * @param originalBytes original class bytes
     * @return transformed bytes, or {@code null} when unchanged
     * @throws InvalidMixinException if this target was already rejected or a validation failure was swallowed
     */
    private byte[] transformStrict(String className, byte[] originalBytes) throws InvalidMixinException {
        synchronized (this) {
            InvalidMixinException failed = failedTargets.get(className);
            if (failed != null) {
                throw failed;
            }

            Slf4jMixinLogger.StrictFailure strictFailure = new Slf4jMixinLogger.StrictFailure();
            byte[] transformed;
            try {
                transformed = ScopedValue.where(Slf4jMixinLogger.STRICT_FAILURE, strictFailure)
                        .call(() -> transformer.transformClass(environment, className, originalBytes));
            } finally {
                publishStrictFailures(className, strictFailure.failures());
            }
            InvalidMixinException first = strictFailure.first();
            if (first != null) {
                throw first;
            }
            return transformed;
        }
    }

    /**
     * Records all targets of required mixins whose validation failures Mixin swallowed during a strict transform.
     *
     * @param className class currently being transformed
     * @param failures  swallowed validation failures from the current transformation
     */
    private void publishStrictFailures(String className, List<InvalidMixinException> failures) {
        for (InvalidMixinException failure : failures) {
            IMixinInfo mixin = failure.getMixin();
            List<String> targets = mixin == null ? List.of() : mixin.getTargetClasses();
            boolean recorded = false;
            if (targets != null) {
                for (String target : targets) {
                    if (target != null && !target.isEmpty()) {
                        failedTargets.putIfAbsent(target.replace('/', '.'), failure);
                        recorded = true;
                    }
                }
            }
            if (!recorded) {
                failedTargets.putIfAbsent(className, failure);
            }
        }
    }

    /**
     * Generates a synthetic class registered by a mixin owned by this transformer.
     *
     * <p>Unknown names only query the registry and never invoke Mixin's generators.
     *
     * @param className binary name of the requested synthetic class
     * @return generated bytecode, or {@code null} if the class is not registered on this instance
     * @throws NullPointerException if {@code className} is null
     * @throws IllegalStateException if a registered synthetic class cannot be generated
     */
    @Override
    public byte[] generateClass(String className) {
        Objects.requireNonNull(className, "Class name cannot be null");
        synchronized (this) {
            synchronized (transformer) {
                ISyntheticClassInfo synthetic = transformer.getExtensions().getSyntheticClassRegistry()
                        .findSyntheticClass(className);
                if (synthetic == null || !registeredMixins.contains(synthetic.getMixin().getClassName())) {
                    return null;
                }
                String owner = FabricUtil.getModId(synthetic.getMixin().getConfig());
                try {
                    byte[] generated = transformer.generateClass(environment, className);
                    if (generated == null) {
                        throw new IllegalStateException("Mixin returned no bytecode for a registered synthetic class");
                    }
                    return generated;
                } catch (Throwable failure) {
                    FatalErrors.rethrowIfFatal(failure);
                    LOGGER.error("Failed to generate synthetic class [{}] for plugin [{}]", className, owner, failure);
                    throw new IllegalStateException(
                            "Failed to generate synthetic class [" + className + "] for plugin [" + owner + "]",
                            failure);
                }
            }
        }
    }

    /**
     * Registers a single mixin class by its fully qualified class name.
     *
     * <p>Package restrictions are validated before any Mixin configuration is created. The mixin must be declared in
     * a named package, its targets must not belong to its own package, and its targets must not belong to the package
     * of an already registered mixin in either direction. Registering an already registered mixin is a no-op.
     *
     * @param mixinClass the fully qualified class name of the mixin (e.g., {@code com.example.PlayerMixin})
     * @throws NullPointerException     if {@code mixinClass} is null
     * @throws IllegalArgumentException if {@code mixinClass} is blank, cannot be found, is not a valid mixin, or
     *                                  conflicts with a registered mixin package
     */
    @Override
    public synchronized void addMixin(String mixinClass) {
        addMixin(mixinClass, null);
    }

    /**
     * Registers a single mixin class owned by a plugin.
     *
     * <p>Package restrictions are validated before any Mixin configuration is created. The mixin must be declared in
     * a named package, its targets must not belong to its own package, and its targets must not belong to the package
     * of an already registered mixin in either direction. Registering an already registered mixin is a no-op.
     *
     * <p>A non-blank owner is attached to the generated Mixin configuration as the
     * {@link FabricUtil#KEY_MOD_ID fabric-modId} decoration, so Mixin messages report the real owning plugin.
     *
     * @param mixinClass the fully qualified class name of the mixin (e.g., {@code com.example.PlayerMixin})
     * @param ownerId    canonical plugin identifier that owns the mixin, or {@code null} when unknown
     * @throws NullPointerException     if {@code mixinClass} is null
     * @throws IllegalArgumentException if {@code mixinClass} is blank, cannot be found, is not a valid mixin, or
     *                                  conflicts with a registered mixin package
     */
    @Override
    public synchronized void addMixin(String mixinClass, String ownerId) {
        Objects.requireNonNull(mixinClass, "mixinClass cannot be null");

        if (mixinClass.isBlank()) {
            throw new IllegalArgumentException("Mixin class name cannot be blank");
        }
        if (registeredMixins.contains(mixinClass)) {
            return;
        }

        String normalizedOwnerId = normalizeOwnerId(ownerId);
        MixinDeclaration validated = validatedDeclarations.remove(mixinClass);
        byte[] classBytes = inspectMixin(mixinClass);
        MixinDeclaration declaration = validated != null && validated.classBytes() == classBytes
                ? validated
                : inspectDeclaration(mixinClass, classBytes);
        validatePackageCompatibility(List.of(declaration));
        registerDeclaration(declaration, normalizedOwnerId);
    }

    /**
     * Checks all declarations without registering them with the active Mixin runtime.
     *
     * <p>This validates that each class exists and carries a {@code @Mixin} annotation with at least one target.
     * Deterministic package restrictions are checked as well: the mixin must be declared in a named package, its
     * targets must not belong to its own package, and every target is checked against all mixin packages declared in
     * this batch and all already registered mixin packages in both directions, regardless of declaration order.
     * Already registered mixins are treated as idempotent no-ops, matching {@link #addMixin}. Target classes are never
     * loaded or resolved. This method does not verify whether individual injections can be applied to the target
     * class.
     *
     * @param mixinClasses fully qualified mixin class names
     * @throws NullPointerException     if the collection or a class name is null
     * @throws IllegalArgumentException if a mixin class name is blank, has no named package, or creates a package
     *                                  conflict with this batch or with already registered mixins
     * @throws RuntimeException         if a mixin cannot be read or is not a valid mixin declaration
     */
    @Override
    public synchronized void validateMixins(Collection<String> mixinClasses) {
        validatedDeclarations.clear();
        List<MixinDeclaration> declarations = parseDeclarations(mixinClasses);
        validatePackageCompatibility(declarations);
        for (MixinDeclaration declaration : declarations) {
            validatedDeclarations.put(declaration.mixinClass(), declaration);
        }
    }

    /**
     * Registers a collection of mixin classes.
     *
     * <p>All declarations are parsed and preflighted before the first registration, so a batch rejected by package
     * validation leaves no partial registrations. Parsed declarations are reused during registration, so their class
     * bytes are not read again. If an individual registration fails after preflight, the failure is propagated; Mixin
     * does not provide a way to unregister configurations created earlier in the same call.
     *
     * @param mixins collection of fully qualified mixin class names
     * @throws NullPointerException     if {@code mixins} or any of its elements is null
     * @throws IllegalArgumentException if any declaration fails preflight validation
     */
    public synchronized void addMixins(Collection<String> mixins) {
        validatedDeclarations.clear();
        List<MixinDeclaration> declarations = parseDeclarations(mixins);
        validatePackageCompatibility(declarations);
        for (MixinDeclaration declaration : declarations) {
            registerDeclaration(declaration, null);
        }
    }

    /**
     * Checks whether this transformer has registered a mixin class.
     *
     * @param mixinClass fully qualified mixin class name
     * @return {@code true} if the class is registered on this instance
     */
    boolean isMixinRegistered(String mixinClass) {
        return registeredMixins.contains(mixinClass);
    }

    private byte[] inspectMixin(String mixinClass) {
        try {
            return classProvider.getClass(mixinClass);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Mixin class not found: " + mixinClass, e);
        }
    }

    private List<MixinDeclaration> parseDeclarations(Collection<String> mixinClasses) {
        Objects.requireNonNull(mixinClasses, "Mixins collection cannot be null");

        List<String> pending = new ArrayList<>(mixinClasses.size());
        for (String mixin : mixinClasses) {
            pending.add(Objects.requireNonNull(mixin, "Mixin class cannot be null"));
        }

        List<MixinDeclaration> declarations = new ArrayList<>(pending.size());
        Set<String> seen = new HashSet<>(pending.size());
        for (String mixin : pending) {
            if (mixin.isBlank()) {
                throw new IllegalArgumentException("Mixin class name cannot be blank");
            }
            if (registeredMixins.contains(mixin) || !seen.add(mixin)) {
                continue;
            }
            declarations.add(inspectDeclaration(mixin));
        }
        return declarations;
    }

    private MixinDeclaration inspectDeclaration(String mixinClass) {
        return inspectDeclaration(mixinClass, inspectMixin(mixinClass));
    }

    private MixinDeclaration inspectDeclaration(String mixinClass, byte[] classBytes) {
        ClassReader reader = MixinIntrospector.classReader(classBytes);
        String innerPrefix = mixinClass.replace('.', '/') + "$";
        boolean[] hasOwnInnerClasses = {false};
        ClassVisitor innerClassVisitor = new ClassVisitor(Opcodes.ASM9) {
            /**
             * Records whether the visited inner class belongs to the mixin itself.
             *
             * @param name binary name of the inner class
             * @param outerName binary name of the declaring class, or {@code null}
             * @param innerName source-level simple name, or {@code null}
             * @param access access flags of the inner class
             */
            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (name.startsWith(innerPrefix)) {
                    hasOwnInnerClasses[0] = true;
                }
            }
        };
        List<String> targets = MixinIntrospector.requireTargets(mixinClass, reader, innerClassVisitor);

        int separator = mixinClass.lastIndexOf('.');
        if (separator <= 0 || separator == mixinClass.length() - 1) {
            throw new IllegalArgumentException(
                    "Mixin class [" + mixinClass + "] must be declared in a named package"
            );
        }

        String packageName = mixinClass.substring(0, separator);
        String simpleName = mixinClass.substring(separator + 1);
        return new MixinDeclaration(
                mixinClass, packageName, simpleName, List.copyOf(targets), isAccessorInterface(reader),
                hasOwnInnerClasses[0], classBytes);
    }

    private static boolean isAccessorInterface(ClassReader reader) {
        if ((reader.getAccess() & Opcodes.ACC_INTERFACE) == 0) {
            return false;
        }
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node.methods.stream()
                .filter(method -> !method.name.startsWith("<") && (method.access & Opcodes.ACC_SYNTHETIC) == 0)
                .allMatch(method -> Annotations.getVisible(method, Accessor.class) != null
                        || Annotations.getVisible(method, Invoker.class) != null);
    }

    private Set<String> findTargetNestHosts(MixinDeclaration declaration) {
        if (!declaration.hasOwnInnerClasses()) {
            return Set.of();
        }

        Set<String> hosts = new HashSet<>();
        for (String target : declaration.targets()) {
            try {
                String nestHost = readNestHost(classProvider.getClass(target));
                if (nestHost != null) {
                    hosts.add(nestHost);
                }
            } catch (ClassNotFoundException e) {
                LOGGER.debug("Skipping missing target [{}] while resolving nest hosts for mixin [{}]",
                        target, declaration.mixinClass());
            }
        }
        return hosts;
    }

    private static String readNestHost(byte[] classBytes) {
        String[] nestHost = {null};
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            /**
             * Captures the binary name of the class's nest host.
             *
             * @param nestHostInternalName internal name of the nest host class
             */
            @Override
            public void visitNestHost(String nestHostInternalName) {
                nestHost[0] = nestHostInternalName.replace('/', '.');
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return nestHost[0];
    }

    private static String normalizeOwnerId(String ownerId) {
        if (ownerId == null) {
            return null;
        }
        String normalized = ownerId.strip();
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * Validates declarations against their own packages, all packages in the batch, and all registered packages.
     *
     * <p>Membership is checked by walking the parent package prefixes of every target and probing package sets, so
     * each target is compared against package names rather than against every declaration. Registered targets are
     * indexed by package prefix, so the reverse check walks registered targets only when the index confirms a
     * conflict.
     *
     * @param declarations new declarations from the current batch
     */
    private void validatePackageCompatibility(List<MixinDeclaration> declarations) {
        if (declarations.isEmpty()) {
            return;
        }

        Set<String> newPackages = new HashSet<>(Math.max(4, declarations.size()));
        for (MixinDeclaration declaration : declarations) {
            newPackages.add(declaration.packageName());
        }

        for (MixinDeclaration declaration : declarations) {
            for (String target : declaration.targets()) {
                String owningPackage = findOwningMixinPackage(target, newPackages);
                if (owningPackage != null) {
                    if (owningPackage.equals(declaration.packageName())) {
                        throw new IllegalArgumentException(
                                "Mixin [" + declaration.mixinClass()
                                        + "] must not share its package with target [" + target + "]"
                        );
                    }
                    throw new IllegalArgumentException(
                            "Target [" + target + "] of mixin [" + declaration.mixinClass()
                                    + "] is inside mixin package [" + owningPackage + "]"
                    );
                }

                String registeredPackage = findOwningMixinPackage(target, registeredMixinPackages);
                if (registeredPackage != null) {
                    throw new IllegalArgumentException(
                            "Target [" + target + "] of mixin [" + declaration.mixinClass()
                                    + "] is inside mixin package [" + registeredPackage + "] (already registered)"
                    );
                }
            }
        }

        // Existing packages already satisfy the reverse invariant against every registered target.
        newPackages.removeAll(registeredMixinPackages);
        if (!newPackages.isEmpty() && conflictsWithRegisteredTarget(newPackages)) {
            for (String target : targetClasses) {
                String owningPackage = findOwningMixinPackage(target, newPackages);
                if (owningPackage != null) {
                    throw new IllegalArgumentException(
                            "Registered target [" + target + "] is inside mixin package [" + owningPackage + "]"
                    );
                }
            }
        }
    }

    private boolean conflictsWithRegisteredTarget(Set<String> packages) {
        for (String packageName : packages) {
            if (registeredTargetPackages.contains(packageName)) {
                return true;
            }
        }
        return false;
    }

    private static String findOwningMixinPackage(String target, Set<String> packages) {
        if (packages.isEmpty()) {
            return null;
        }

        int separator = target.lastIndexOf('.');
        while (separator > 0) {
            String candidate = target.substring(0, separator);
            if (packages.contains(candidate)) {
                return candidate;
            }
            separator = candidate.lastIndexOf('.');
        }
        return null;
    }

    private void registerDeclaration(MixinDeclaration declaration, String ownerId) {
        if (registeredMixins.contains(declaration.mixinClass())) {
            return;
        }
        Set<String> targetNestHosts = findTargetNestHosts(declaration);
        if (!registeredMixins.add(declaration.mixinClass())) {
            return;
        }

        try {
            registerConfiguration(declaration, ownerId);
            for (String target : declaration.targets()) {
                registerTarget(target);
            }
            nestHostTargets.addAll(targetNestHosts);
            registeredMixinPackages.add(declaration.packageName());
            if (declaration.accessorInterface()) {
                accessorMixins.add(declaration.mixinClass());
            }
            LOGGER.debug(
                    "Registered mixin transformer: [{}] targeting {}", declaration.mixinClass(), declaration.targets()
            );
        } catch (RuntimeException e) {
            registeredMixins.remove(declaration.mixinClass());
            throw e;
        }
    }

    private void registerTarget(String target) {
        if (!targetClasses.add(target)) {
            return;
        }
        int separator = target.lastIndexOf('.');
        while (separator > 0) {
            String packagePrefix = target.substring(0, separator);
            if (!registeredTargetPackages.add(packagePrefix)) {
                break;
            }
            separator = packagePrefix.lastIndexOf('.');
        }
    }

    private void registerConfiguration(MixinDeclaration declaration, String ownerId) {
        long sequence = CONFIG_SEQUENCE.incrementAndGet();
        String configName = "mixins/host/" + sequence + ".json";
        String config = mixinConfig(declaration.packageName(), declaration.simpleName(), sequence);
        MixinHostService.registerConfig(configName, config);
        Mixins.addConfiguration(configName);
        requestConfigSelection();

        Config registered = findConfiguration(Mixins.getConfigs(), configName);
        if (registered == null) {
            throw new IllegalStateException(
                    "Mixin configuration [" + configName + "] was rejected for " + declaration.mixinClass());
        }
        if (ownerId != null) {
            registered.getConfig().decorate(FabricUtil.KEY_MOD_ID, ownerId);
        }
        LOGGER.trace("Registered Mixin configuration [{}] for {}", registered.getName(), declaration.mixinClass());
    }

    private static Config findConfiguration(Set<Config> configurations, String name) {
        // Mixin appends new configs, but custom sets or parent configs may require the ordinary search.
        if (configurations instanceof SequencedSet<Config> ordered && !ordered.isEmpty()) {
            Config last = ordered.getLast();
            if (last != null && name.equals(last.getName())) {
                return last;
            }
        }
        for (Config candidate : configurations) {
            if (name.equals(candidate.getName())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Requests another configuration selection pass from Mixin.
     *
     * <p>Mixin only looks for newly registered configurations while no mixin has been applied in the current phase.
     * Avrix can register plugin mixins after game classes have already been transformed, so the processed counter is
     * reset to let the next transform pick up newly registered configurations.
     */
    private void requestConfigSelection() {
        Object activeTransformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        if (activeTransformer == null) {
            return;
        }

        try {
            processorField = resolveField(processorField, activeTransformer.getClass(), "processor");
            Object processor = processorField.get(activeTransformer);

            transformedCountField = resolveField(transformedCountField, processor.getClass(), "transformedCount");
            transformedCountField.setInt(processor, 0);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Unable to request a new Mixin configuration selection pass", e);
        }
    }

    private static Field resolveField(Field current, Class<?> owner, String name) throws NoSuchFieldException {
        if (current != null && current.getDeclaringClass() == owner) {
            return current;
        }
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private record MixinDeclaration(
            String mixinClass,
            String packageName,
            String simpleName,
            List<String> targets,
            boolean accessorInterface,
            boolean hasOwnInnerClasses,
            byte[] classBytes
    ) {
    }

    private String mixinConfig(String packageName, String simpleName, long sequence) {
        if (sequence > (long) Integer.MAX_VALUE - BASE_PRIORITY) {
            throw new IllegalStateException(
                    "Mixin configuration priority overflow at sequence [" + sequence
                            + "]: maximum supported priority is " + Integer.MAX_VALUE
            );
        }
        int priority = BASE_PRIORITY + (int) sequence;
        return new StringBuilder(192)
                .append('{')
                .append("\"required\":").append(strict).append(',')
                .append("\"target\":\"@env(").append(environment.getPhase()).append(")\",")
                .append("\"package\":\"").append(packageName).append("\",")
                .append("\"minVersion\":\"0.8.7\",")
                .append("\"compatibilityLevel\":\"JAVA_25\",")
                .append("\"priority\":").append(priority).append(',')
                .append("\"mixins\":[\"").append(simpleName).append("\"]")
                .append('}')
                .toString();
    }
}
