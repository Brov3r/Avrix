package com.avrix.plugins;

import com.avrix.core.Metadata;
import com.avrix.utils.Constants;
import com.github.zafarkhaja.semver.Version;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Resolves plugin dependencies and produces a deterministic topological load order.
 */
public final class DependencyResolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(DependencyResolver.class);

    private final Set<String> corePluginIds;
    private final List<Metadata> corePlugins;
    private final boolean strict;

    /**
     * Constructs a lenient resolver with the identifiers reserved for core components.
     *
     * @param corePlugins core plugin descriptors whose identifiers cannot be used by user plugins
     * @throws NullPointerException if {@code corePlugins} is null
     */
    public DependencyResolver(Collection<Metadata> corePlugins) {
        this(corePlugins, false);
    }

    /**
     * Constructs a resolver with the identifiers reserved for core components.
     *
     * @param corePlugins core plugin descriptors whose identifiers cannot be used by user plugins
     * @param strict      whether declared plugin conflicts should abort resolution
     * @throws NullPointerException if {@code corePlugins} is null
     */
    public DependencyResolver(Collection<Metadata> corePlugins, boolean strict) {
        Objects.requireNonNull(corePlugins, "Core plugins cannot be null");

        Set<String> ids = new TreeSet<>();
        for (Metadata corePlugin : corePlugins) {
            ids.add(corePlugin.id());
        }
        this.corePluginIds = Set.copyOf(ids);
        this.corePlugins = List.copyOf(corePlugins);
        this.strict = strict;
    }

    /**
     * Resolves the dependency graph and returns a deterministic user plugin load order.
     * <p>
     * Wildcard ordering yields to transitive dependencies and explicit ordering rules. Wildcard edges are considered
     * in identifier order and are omitted when they would introduce a cycle; explicit cycles remain errors.
     *
     * @param candidates candidate plugin descriptors, including core descriptors
     * @return ordered list of user plugins, with core descriptors omitted
     * @throws NullPointerException  if {@code candidates} is null
     * @throws ResolutionFailure     if identifiers collide, a reserved ID is used, dependencies are missing,
     *                               version constraints are invalid, a conflict is detected in strict mode, or a cycle
     *                               is detected
     */
    public List<Metadata> resolve(Collection<Metadata> candidates) {
        Objects.requireNonNull(candidates, "Candidates list cannot be null");

        Map<String, Metadata> registry = new TreeMap<>();
        for (Metadata meta : candidates) {
            String id = meta.id();

            if (isReservedId(id) && !corePluginIds.contains(id)) {
                throw new ResolutionFailure(
                        Set.of(id),
                        "Plugin ID [%s] is reserved for a core component".formatted(id)
                );
            }

            if (registry.put(id, meta) != null) {
                throw new ResolutionFailure(Set.of(id), "Duplicate plugin identifier [%s]".formatted(id));
            }
        }

        validateConflicts(registry.values(), registry);

        Map<String, Set<String>> adjacencyList = new TreeMap<>();
        for (String id : registry.keySet()) {
            adjacencyList.put(id, new TreeSet<>());
        }

        Set<String> wildcardBeforePlugins = new TreeSet<>();
        Set<String> wildcardAfterPlugins = new TreeSet<>();

        for (Metadata meta : registry.values()) {
            String currentId = meta.id();

            if (meta.loadBefore().contains("*") && meta.loadAfter().contains("*")) {
                throw new ResolutionFailure(Set.of(currentId),
                        "Plugin [%s] cannot declare both loadBefore and loadAfter wildcards".formatted(currentId)
                );
            }

            for (Map.Entry<String, String> dependency : meta.dependencies().entrySet()) {
                Metadata requiredMeta = validateDependency(
                        meta, dependency.getKey(), dependency.getValue(), registry);
                adjacencyList.get(requiredMeta.id()).add(currentId);
            }

            for (String afterId : meta.loadAfter()) {
                if ("*".equals(afterId)) {
                    wildcardAfterPlugins.add(currentId);
                } else if (currentId.equals(afterId)) {
                    throw new ResolutionFailure(
                            Set.of(currentId),
                            "Plugin [%s] cannot declare loadAfter itself".formatted(currentId)
                    );
                } else {
                    Metadata afterMeta = registry.get(afterId);
                    if (afterMeta == null) {
                        LOGGER.warn("Plugin [{}] declares loadAfter for unknown plugin [{}]", currentId, afterId);
                    } else {
                        adjacencyList.get(afterMeta.id()).add(currentId);
                    }
                }
            }

            for (String beforeId : meta.loadBefore()) {
                if ("*".equals(beforeId)) {
                    wildcardBeforePlugins.add(currentId);
                } else if (currentId.equals(beforeId)) {
                    throw new ResolutionFailure(
                            Set.of(currentId),
                            "Plugin [%s] cannot declare loadBefore itself".formatted(currentId)
                    );
                } else {
                    Metadata beforeMeta = registry.get(beforeId);
                    if (beforeMeta == null) {
                        LOGGER.warn("Plugin [{}] declares loadBefore for unknown plugin [{}]", currentId, beforeId);
                    } else {
                        adjacencyList.get(currentId).add(beforeMeta.id());
                    }
                }
            }
        }

        applyWildcardOrdering(adjacencyList, wildcardBeforePlugins, wildcardAfterPlugins);

        Map<String, Integer> inDegrees = new HashMap<>();
        for (String id : registry.keySet()) {
            inDegrees.put(id, 0);
        }

        for (Set<String> outgoingEdges : adjacencyList.values()) {
            for (String target : outgoingEdges) {
                inDegrees.put(target, inDegrees.get(target) + 1);
            }
        }

        Queue<String> queue = new PriorityQueue<>();
        for (Map.Entry<String, Integer> entry : inDegrees.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
            }
        }

        List<Metadata> sortedList = new ArrayList<>(registry.size());
        while (!queue.isEmpty()) {
            String currentId = queue.poll();
            sortedList.add(registry.get(currentId));

            for (String neighbor : adjacencyList.get(currentId)) {
                int updatedDegree = inDegrees.get(neighbor) - 1;
                inDegrees.put(neighbor, updatedDegree);

                if (updatedDegree == 0) {
                    queue.add(neighbor);
                }
            }
        }

        if (sortedList.size() != registry.size()) {
            Set<String> residual = new HashSet<>();
            for (Map.Entry<String, Integer> entry : inDegrees.entrySet()) {
                if (entry.getValue() > 0) {
                    residual.add(entry.getKey());
                }
            }
            Set<String> circularIds = findCycleMembers(residual, adjacencyList);
            throw new ResolutionFailure(
                    circularIds,
                    "Cyclic plugin dependency or load order detected. Circular nodes: " + String.join(", ", circularIds)
            );
        }

        List<Metadata> userPluginsOrder = sortedList.stream()
                .filter(meta -> !corePluginIds.contains(meta.id()))
                .toList();

        LOGGER.debug("Topological sort resolved: {} user plugin(s) ({} core entries omitted from execution queue)",
                userPluginsOrder.size(), corePluginIds.size());

        return List.copyOf(userPluginsOrder);
    }

    /**
     * Resolves the load order after excluding invalid plugins and their unavailable hard dependents.
     * <p>
     * Duplicate user IDs and cycle members are excluded entirely. Soft ordering references to excluded plugins
     * do not prevent otherwise valid plugins from loading. One core occurrence per identifier is retained, preferring
     * the registered instance and otherwise accepting an equal copy. Additional equal copies are reported as
     * duplicates.
     * <p>
     * Missing or version-incompatible hard dependencies are propagated without rebuilding the graph for every
     * excluded dependent. Each failure describes the immediate dependency that is unavailable when that descriptor
     * is excluded.
     *
     * @param candidates candidate descriptors, including the core descriptors supplied to this resolver
     * @param failures consumer receiving a failure for each excluded user descriptor
     * @return deterministic order of the remaining user plugins
     * @throws NullPointerException if either argument is null
     * @throws IllegalStateException if a failure cannot be resolved by excluding user plugins
     */
    public List<Metadata> resolveAvailable(Collection<Metadata> candidates, Consumer<PluginLoadResult> failures) {
        Objects.requireNonNull(candidates, "Candidates list cannot be null");
        Objects.requireNonNull(failures, "Failure consumer cannot be null");
        List<Metadata> remaining = new ArrayList<>(candidates);
        Map<String, Metadata> protectedCoreDescriptors = selectCoreDescriptors(remaining);
        while (true) {
            try {
                return resolve(remaining);
            } catch (ResolutionFailure failure) {
                Set<String> retainedCoreIds = new HashSet<>();
                boolean removed = remaining.removeIf(meta -> {
                    if (!failure.pluginIds.contains(meta.id())) {
                        return false;
                    }
                    if (protectedCoreDescriptors.get(meta.id()) == meta && retainedCoreIds.add(meta.id())) {
                        return false;
                    }
                    failures.accept(PluginLoadResult.failed(meta.id(), failure));
                    return true;
                });
                if (!removed) {
                    throw failure;
                }
                if (failure.unavailableDependency) {
                    excludeUnavailableDependents(remaining, protectedCoreDescriptors, failures);
                }
            }
        }
    }

    /**
     * Validates one hard dependency against the current registry.
     *
     * @param meta descriptor requiring the dependency
     * @param requiredId required component identifier
     * @param constraint version range required by the descriptor
     * @param registry components available for dependency validation
     * @return the compatible required descriptor
     * @throws ResolutionFailure if the dependency is invalid, missing, or incompatible
     */
    private static Metadata validateDependency(
            Metadata meta,
            String requiredId,
            String constraint,
            Map<String, Metadata> registry
    ) {
        String currentId = meta.id();
        if (currentId.equals(requiredId)) {
            throw new ResolutionFailure(
                    Set.of(currentId),
                    "Plugin [%s] cannot depend on itself".formatted(currentId)
            );
        }
        try {
            SemVerConstraints.validate(constraint);
        } catch (IllegalArgumentException e) {
            throw new ResolutionFailure(Set.of(currentId),
                    "Invalid version constraint in plugin [%s] for dependency [%s]: %s"
                            .formatted(currentId, requiredId, e.getMessage()), e
            );
        }
        Metadata requiredMeta = registry.get(requiredId);
        if (requiredMeta == null) {
            throw new ResolutionFailure(Set.of(currentId),
                    "Plugin [%s] depends on missing component [%s]".formatted(currentId, requiredId), null, true
            );
        }
        Version actualVersion;
        try {
            actualVersion = Version.parse(requiredMeta.version());
        } catch (Exception e) {
            throw new ResolutionFailure(Set.of(currentId),
                    "Invalid version [%s] declared by plugin [%s] required by plugin [%s]"
                            .formatted(requiredMeta.version(), requiredMeta.id(), currentId), e
            );
        }
        boolean satisfies;
        try {
            satisfies = actualVersion.satisfies(constraint);
        } catch (Exception e) {
            throw new ResolutionFailure(Set.of(currentId),
                    "Invalid version constraint in plugin [%s] for dependency [%s]: %s"
                            .formatted(currentId, requiredId, e.getMessage()), e
            );
        }
        if (!satisfies) {
            throw new ResolutionFailure(Set.of(currentId),
                    "Plugin [%s] requires [%s] matching [%s], but found version [%s]"
                            .formatted(currentId, requiredId, constraint, requiredMeta.version()),
                    null,
                    true
            );
        }
        return requiredMeta;
    }

    /**
     * Excludes a missing- or incompatible-dependency cascade while preserving validation and protected-core
     * precedence.
     *
     * @param remaining unique descriptors after an unavailable-dependency failure has been removed
     * @param protectedCoreDescriptors selected core instances that must not be excluded
     * @param failures consumer receiving a fresh immediate cause for each excluded descriptor
     */
    private static void excludeUnavailableDependents(
            List<Metadata> remaining,
            Map<String, Metadata> protectedCoreDescriptors,
            Consumer<PluginLoadResult> failures
    ) {
        Map<String, Metadata> registry = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        for (Metadata meta : remaining) {
            registry.put(meta.id(), meta);
            for (String requiredId : meta.dependencies().keySet()) {
                dependents.computeIfAbsent(requiredId, key -> new ArrayList<>()).add(meta.id());
            }
        }
        // The first pass preserves earlier validation failures; only invalidated dependents are revisited.
        Queue<String> pending = new PriorityQueue<>(registry.keySet());
        Set<String> scheduled = new HashSet<>(registry.keySet());
        while (!pending.isEmpty()) {
            String id = pending.poll();
            scheduled.remove(id);
            Metadata meta = registry.get(id);
            if (meta.loadBefore().contains("*") && meta.loadAfter().contains("*")) {
                break;
            }
            try {
                for (Map.Entry<String, String> dependency : meta.dependencies().entrySet()) {
                    validateDependency(meta, dependency.getKey(), dependency.getValue(), registry);
                }
            } catch (ResolutionFailure failure) {
                if (!failure.unavailableDependency || protectedCoreDescriptors.get(id) == meta) {
                    break;
                }
                registry.remove(id);
                failures.accept(PluginLoadResult.failed(id, failure));
                for (String dependent : dependents.getOrDefault(id, List.of())) {
                    if (registry.containsKey(dependent) && scheduled.add(dependent)) {
                        pending.add(dependent);
                    }
                }
                continue;
            }
            // Other validation failures must retain their normal diagnostics before later unavailable dependencies.
            if (meta.loadAfter().contains(id) || meta.loadBefore().contains(id)) {
                break;
            }
        }
        remaining.removeIf(meta -> !registry.containsKey(meta.id()));
    }

    /**
     * Adds wildcard edges without reversing any path already required by the graph.
     * <p>
     * Ancestor masks are updated once per wildcard batch, including paths introduced by earlier batches. The masks
     * use at most a quadratic number of bits and are only built when wildcard ordering is requested.
     *
     * @param graph dependency and explicit-order edges, updated with compatible wildcard edges
     * @param beforePlugins wildcard-before identifiers in deterministic order
     * @param afterPlugins wildcard-after identifiers in deterministic order
     */
    private static void applyWildcardOrdering(
            Map<String, Set<String>> graph,
            Set<String> beforePlugins,
            Set<String> afterPlugins
    ) {
        if (beforePlugins.isEmpty() && afterPlugins.isEmpty()) {
            return;
        }

        Map<String, Integer> positions = new HashMap<>();
        for (String id : graph.keySet()) {
            positions.put(id, positions.size());
        }
        Map<String, BitSet> ancestors = collectAncestors(graph, positions);
        if (ancestors == null) {
            // Explicit cycles must be diagnosed without recruiting unrelated plugins through wildcard edges.
            return;
        }

        for (String currentId : beforePlugins) {
            int currentPosition = positions.get(currentId);
            BitSet currentAncestors = ancestors.get(currentId);
            BitSet targets = new BitSet();
            for (String otherId : graph.keySet()) {
                int otherPosition = positions.get(otherId);
                if (!otherId.equals(currentId) && !currentAncestors.get(otherPosition)) {
                    graph.get(currentId).add(otherId);
                    targets.set(otherPosition);
                }
            }

            // A batch with one source cannot create new ancestors of that source.
            for (Map.Entry<String, BitSet> entry : ancestors.entrySet()) {
                BitSet predecessors = entry.getValue();
                if (targets.get(positions.get(entry.getKey())) || predecessors.intersects(targets)) {
                    predecessors.or(currentAncestors);
                    predecessors.set(currentPosition);
                }
            }
        }

        for (String currentId : afterPlugins) {
            int currentPosition = positions.get(currentId);
            BitSet addedAncestors = new BitSet();
            for (String otherId : graph.keySet()) {
                BitSet otherAncestors = ancestors.get(otherId);
                if (!otherId.equals(currentId) && !otherAncestors.get(currentPosition)) {
                    graph.get(otherId).add(currentId);
                    addedAncestors.or(otherAncestors);
                    addedAncestors.set(positions.get(otherId));
                }
            }

            // A batch with one destination only changes that destination and its existing descendants.
            for (Map.Entry<String, BitSet> entry : ancestors.entrySet()) {
                BitSet predecessors = entry.getValue();
                if (entry.getKey().equals(currentId) || predecessors.get(currentPosition)) {
                    predecessors.or(addedAncestors);
                }
            }
        }
    }

    /**
     * Collects transitive ancestors in a topological pass without a graph traversal for each wildcard pair.
     *
     * @param graph dependency and explicit-order edges before wildcard expansion
     * @param positions bit positions assigned to graph identifiers
     * @return ancestor masks, or {@code null} if the explicit graph contains a cycle
     */
    private static Map<String, BitSet> collectAncestors(
            Map<String, Set<String>> graph,
            Map<String, Integer> positions
    ) {
        Map<String, BitSet> ancestors = new HashMap<>();
        Map<String, Integer> inDegrees = new HashMap<>();
        for (String id : graph.keySet()) {
            ancestors.put(id, new BitSet());
            inDegrees.put(id, 0);
        }
        for (Set<String> outgoing : graph.values()) {
            for (String target : outgoing) {
                inDegrees.put(target, inDegrees.get(target) + 1);
            }
        }
        ArrayDeque<String> pending = new ArrayDeque<>();
        for (String id : graph.keySet()) {
            if (inDegrees.get(id) == 0) {
                pending.addLast(id);
            }
        }

        int visited = 0;
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            visited++;
            for (String target : graph.get(id)) {
                BitSet targetAncestors = ancestors.get(target);
                targetAncestors.or(ancestors.get(id));
                targetAncestors.set(positions.get(id));
                int remainingDegree = inDegrees.get(target) - 1;
                inDegrees.put(target, remainingDegree);
                if (remainingDegree == 0) {
                    pending.addLast(target);
                }
            }
        }
        return visited == graph.size() ? ancestors : null;
    }

    /**
     * Selects at most one protected core descriptor per identifier from the supplied candidates.
     *
     * @param candidates descriptors that may contain canonical core instances, equal copies, and user duplicates
     * @return selected instances, preferring registration identity over value equality
     */
    private Map<String, Metadata> selectCoreDescriptors(List<Metadata> candidates) {
        Map<String, Metadata> selected = new HashMap<>();
        for (Metadata core : corePlugins) {
            for (Metadata candidate : candidates) {
                if (candidate == core) {
                    selected.put(core.id(), candidate);
                    break;
                }
                if (candidate.equals(core)) {
                    selected.putIfAbsent(core.id(), candidate);
                }
            }
        }
        return selected;
    }

    /**
     * Finds identifiers that belong to a cycle in the residual graph left by the topological sort.
     * <p>
     * Iterative Kosaraju passes scan only residual nodes, avoid recursion depth limits, and exclude acyclic
     * connectors that merely lead from one cyclic component to another.
     *
     * @param residual nodes with positive in-degree after the topological sort
     * @param graph adjacency from prerequisites to dependents
     * @return sorted identifiers of nodes belonging to a cyclic strongly connected component
     */
    private static Set<String> findCycleMembers(Set<String> residual, Map<String, Set<String>> graph) {
        Set<String> visited = new HashSet<>();
        List<String> finishOrder = new ArrayList<>(residual.size());
        ArrayDeque<DfsFrame> dfsStack = new ArrayDeque<>();
        for (String start : residual) {
            if (!visited.add(start)) {
                continue;
            }
            dfsStack.push(new DfsFrame(start, graph.get(start).iterator()));
            while (!dfsStack.isEmpty()) {
                DfsFrame frame = dfsStack.peek();
                if (frame.neighbors().hasNext()) {
                    String next = frame.neighbors().next();
                    if (residual.contains(next) && visited.add(next)) {
                        dfsStack.push(new DfsFrame(next, graph.get(next).iterator()));
                    }
                } else {
                    dfsStack.pop();
                    finishOrder.add(frame.node());
                }
            }
        }

        Map<String, List<String>> reverse = new HashMap<>();
        for (String node : residual) {
            for (String target : graph.get(node)) {
                if (residual.contains(target)) {
                    reverse.computeIfAbsent(target, key -> new ArrayList<>()).add(node);
                }
            }
        }

        Set<String> cycleMembers = new TreeSet<>();
        visited.clear();
        List<String> component = new ArrayList<>();
        ArrayDeque<String> stack = new ArrayDeque<>();
        for (int index = finishOrder.size() - 1; index >= 0; index--) {
            String start = finishOrder.get(index);
            if (!visited.add(start)) {
                continue;
            }
            component.clear();
            stack.push(start);
            while (!stack.isEmpty()) {
                String node = stack.pop();
                component.add(node);
                for (String predecessor : reverse.getOrDefault(node, List.of())) {
                    if (visited.add(predecessor)) {
                        stack.push(predecessor);
                    }
                }
            }
            if (component.size() > 1 || graph.get(start).contains(start)) {
                cycleMembers.addAll(component);
            }
        }
        return cycleMembers;
    }

    private record DfsFrame(String node, Iterator<String> neighbors) {
    }

    private static final class ResolutionFailure extends IllegalStateException {
        private final Set<String> pluginIds;
        private final boolean unavailableDependency;

        private ResolutionFailure(Set<String> pluginIds, String message) {
            this(pluginIds, message, null);
        }

        private ResolutionFailure(Set<String> pluginIds, String message, Throwable cause) {
            this(pluginIds, message, cause, false);
        }

        private ResolutionFailure(
                Set<String> pluginIds,
                String message,
                Throwable cause,
                boolean unavailableDependency
        ) {
            super(message, cause);
            this.pluginIds = Set.copyOf(pluginIds);
            this.unavailableDependency = unavailableDependency;
        }
    }

    /**
     * Validates declared plugin conflicts against installed plugins.
     * <p>
     * A single declaration is sufficient: if plugin A declares a conflict with B, the conflict is reported even when B
     * does not declare A. Conflict identifiers use the canonical lower-case form validated by {@link Metadata}, and
     * declarations against plugins that are not installed are ignored.
     *
     * @param installedPlugins installed plugin descriptors in deterministic order
     * @param registry         installed plugin descriptors keyed by identifier
     * @throws IllegalStateException if strict mode is enabled and a conflict is detected
     */
    private void validateConflicts(
            Collection<Metadata> installedPlugins,
            Map<String, Metadata> registry
    ) {
        for (Metadata metadata : installedPlugins) {
            Set<String> checkedConflicts = new TreeSet<>();
            for (String conflictId : metadata.conflicts()) {
                if (!checkedConflicts.add(conflictId)) {
                    continue;
                }

                Metadata conflictingPlugin = registry.get(conflictId);
                if (conflictingPlugin == null) {
                    continue;
                }

                String message = "Plugin [%s] conflicts with installed plugin [%s]"
                        .formatted(metadata.id(), conflictingPlugin.id());
                if (strict) {
                    throw new IllegalStateException(message);
                }
                LOGGER.warn(message);
            }
        }
    }

    private static boolean isReservedId(String id) {
        return Constants.LOADER_ID.equals(id) || JavaRuntimeComponent.ID.equals(id);
    }
}
