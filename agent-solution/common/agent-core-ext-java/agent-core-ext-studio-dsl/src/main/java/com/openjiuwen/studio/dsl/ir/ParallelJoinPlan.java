/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of Python {@code ir_parallel_utils.build_parallel_join_plan} (fork/join rewrite).
 *
 * @since 0.1.1
 */
public final class ParallelJoinPlan {
    private static final Pattern NON_ID = Pattern.compile("[^0-9a-zA-Z_]+");

    /**
     * Studio {@code IrAdapterService} concatenates nested parallel group ids with this separator.
     */
    private static final String PARALLEL_ID_SEPARATOR = ",";

    private final Map<EdgeKey, String> terminalToDone = new HashMap<>();

    /**
     * joins.
     */
    private final Map<JoinKey, JoinSpec> joins = new LinkedHashMap<>();

    /**
     * done nodes.
     *
     * @return {@code Set<String>} result
     */
    public Set<String> doneNodes() {
        Set<String> out = new LinkedHashSet<>();
        for (JoinSpec spec : joins.values()) {
            for (Lane lane : spec.lanes()) {
                out.add(lane.doneNode());
            }
        }
        return out;
    }

    /**
     * join targets.
     *
     * @return {@code Set<String>} result
     */
    public Set<String> joinTargets() {
        Set<String> out = new LinkedHashSet<>();
        for (JoinSpec spec : joins.values()) {
            out.add(spec.joinTarget());
        }
        return out;
    }

    /**
     * join specs.
     *
     * @return {@code Collection<JoinSpec>} result
     */
    public Collection<JoinSpec> joinSpecs() {
        return Collections.unmodifiableCollection(joins.values());
    }

    /**
     * Detect non-stream terminals on mixed parallel lanes (Python {@code
     * _detect_mixed_lane_sentinels}).
     *
     * @param streamDoneNodes lane-done ids that expect stream input (TRANSFORM)
     * @param streamSourceIds IR component ids that produce stream
     * @return non-stream terminal id → sentinel component id
     */
    public Map<String, String> detectMixedLaneSentinels(
            Set<String> streamDoneNodes, Set<String> streamSourceIds) {
        Map<String, String> sentinels = new LinkedHashMap<>();
        if (streamDoneNodes == null || streamDoneNodes.isEmpty()) {
            return sentinels;
        }
        Set<String> streamSources = streamSourceIds == null ? Set.of() : streamSourceIds;
        for (JoinSpec join : joins.values()) {
            collectSentinelsForJoin(join, streamDoneNodes, streamSources, sentinels);
        }
        return sentinels;
    }

    private static void collectSentinelsForJoin(
            JoinSpec join,
            Set<String> streamDoneNodes,
            Set<String> streamSources,
            Map<String, String> sentinels) {
        for (Lane lane : join.lanes()) {
            if (!streamDoneNodes.contains(lane.doneNode())) {
                continue;
            }
            String doneKey = sanitize(lane.doneNode());
            for (Incoming terminal : lane.terminals()) {
                putSentinelIfNeeded(terminal.source(), streamSources, doneKey, sentinels);
            }
        }
    }

    private static void putSentinelIfNeeded(
            String terminalSource,
            Set<String> streamSources,
            String doneKey,
            Map<String, String> sentinels) {
        if (streamSources.contains(terminalSource) || sentinels.containsKey(terminalSource)) {
            return;
        }
        sentinels.put(
                terminalSource, "_lane_sentinel__" + doneKey + "__" + sanitize(terminalSource));
    }

    /**
     * rewrite target.
     *
     * @param source String value
     * @param target String value
     * @param branchId String value
     * @return {@code Optional<String>} result
     */
    public Optional<String> rewriteTarget(String source, String target, String branchId) {
        String keyBranch = (branchId == null || branchId.isBlank()) ? null : branchId;
        String rewritten = terminalToDone.get(new EdgeKey(source, target, keyBranch));
        return rewritten == null ? Optional.empty() : Optional.of(rewritten);
    }

    /**
     * build.
     *
     * <p>When Studio export omits {@code parallelBranchId}, Aggregation fan-in (≥2 predecessors
     * sharing a detectable fork) is inferred and merged with explicit marks. Explicit marks win.
     * Sources that fan out with {@code branchId} (conditional if/else) are never inferred as
     * parallel forks.
     *
     * <p>Nested parallel exports may put several group ids in one {@code parallelBranchId}
     * field, joined by {@code ,} (Studio {@code IrAdapterService}). Those tokens are split and
     * matched by set intersection so fork/join still binds.
     *
     * @param connections {@code List<Map<String, Object>>} value
     * @param nodeById {@code Map<String, Map<String, Object>>} value
     * @return ParallelJoinPlan result
     */
    public static ParallelJoinPlan build(
            List<Map<String, Object>> connections, Map<String, Map<String, Object>> nodeById) {
        ParallelJoinPlan plan = new ParallelJoinPlan();
        Map<String, Set<String>> adjacency = buildAdjacency(connections, nodeById);
        ForkJoinGroups marked = collectForkJoinGroups(connections);
        ForkJoinGroups inferred = inferAggregationForkJoins(connections, nodeById, adjacency, marked);
        ForkJoinGroups groups = mergeForkJoinGroups(marked, inferred);
        materializeJoins(plan, groups, adjacency, nodeById);
        return plan;
    }

    /**
     * fork join groups.
     *
     * @param forkGroups Map<String, Map<String, Set<String>>> value
     * @param joinGroups Map<String, Map<String, List<Incoming>>> value
     * @return record result
     */
    private record ForkJoinGroups(
            Map<String, Map<String, Set<String>>> forkGroups,
            Map<String, Map<String, List<Incoming>>> joinGroups) {}

    /**
     * collect fork join groups.
     *
     * <p>Each {@code parallelBranchId} may list several group ids separated by
     * {@link #PARALLEL_ID_SEPARATOR}; every token is registered so nested joins match their forks.
     *
     * @param connections List<Map<String, Object>> value
     * @return ForkJoinGroups result
     */
    private static ForkJoinGroups collectForkJoinGroups(List<Map<String, Object>> connections) {
        Map<String, Map<String, Set<String>>> forkGroups = new HashMap<>();
        Map<String, Map<String, List<Incoming>>> joinGroups = new HashMap<>();
        for (Map<String, Object> connection : connections) {
            Map<String, Object> sourceInfo = mapOf(connection.get("source"));
            Map<String, Object> targetInfo = mapOf(connection.get("target"));
            String source = componentId(sourceInfo);
            String target = componentId(targetInfo);
            if (source.isEmpty() || target.isEmpty()) {
                continue;
            }
            if (source.endsWith("_input") || target.endsWith("_output")) {
                continue;
            }
            String branchId = blankToOptional(text(sourceInfo.get("branchId"))).orElse(null);
            for (String parallelId : splitParallelBranchIds(text(sourceInfo.get("parallelBranchId")))) {
                forkGroups
                        .computeIfAbsent(parallelId, k -> new HashMap<>())
                        .computeIfAbsent(source, k -> new LinkedHashSet<>())
                        .add(target);
            }
            for (String parallelId : splitParallelBranchIds(text(targetInfo.get("parallelBranchId")))) {
                List<Incoming> bucket =
                        joinGroups
                                .computeIfAbsent(parallelId, k -> new HashMap<>())
                                .computeIfAbsent(target, k -> new ArrayList<>());
                addIncomingUnique(bucket, new Incoming(source, branchId));
            }
        }
        return new ForkJoinGroups(forkGroups, joinGroups);
    }

    /**
     * Split a Studio {@code parallelBranchId} into atomic group ids.
     *
     * @param raw field value; may be blank, single id, or comma-joined ids
     * @return ordered unique tokens (empty when none)
     */
    static List<String> splitParallelBranchIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String part : raw.split(PARALLEL_ID_SEPARATOR, -1)) {
            String token = part.trim();
            if (!token.isEmpty()) {
                ids.add(token);
            }
        }
        return List.copyOf(ids);
    }

    /**
     * Appends {@code incoming} when the same source/branchId pair is not already present.
     *
     * @param bucket mutable incoming list for one join target
     * @param incoming edge to add
     */
    private static void addIncomingUnique(List<Incoming> bucket, Incoming incoming) {
        for (Incoming existing : bucket) {
            if (Objects.equals(existing.source(), incoming.source())
                    && Objects.equals(existing.branchId(), incoming.branchId())) {
                return;
            }
        }
        bucket.add(incoming);
    }

    /**
     * Infer fork/join groups for Aggregation nodes exported without parallelBranchId.
     *
     * @param connections IR connections
     * @param nodeById component id to IR node
     * @param adjacency forward adjacency
     * @param marked explicitly marked fork/join groups
     * @return inferred ForkJoinGroups (may be empty)
     */
    private static ForkJoinGroups inferAggregationForkJoins(
            List<Map<String, Object>> connections,
            Map<String, Map<String, Object>> nodeById,
            Map<String, Set<String>> adjacency,
            ForkJoinGroups marked) {
        Map<String, Map<String, Set<String>>> forkGroups = new HashMap<>();
        Map<String, Map<String, List<Incoming>>> joinGroups = new HashMap<>();
        Set<String> markedJoinTargets = markedJoinTargets(marked);
        Set<String> branchFanOutSources = sourcesWithBranchIdEdges(connections);
        Map<String, List<Incoming>> incomingByTarget = collectIncomingByTarget(connections);
        for (Map.Entry<String, List<Incoming>> e : incomingByTarget.entrySet()) {
            String joinTarget = e.getKey();
            if (markedJoinTargets.contains(joinTarget)) {
                continue;
            }
            if (!isAggregateType(nodeType(nodeById, joinTarget))) {
                continue;
            }
            List<Incoming> incoming = e.getValue();
            if (incoming.size() < 2) {
                continue;
            }
            Optional<String> forkOpt =
                    findCoveringFork(incoming, adjacency, joinTarget, nodeById, branchFanOutSources);
            if (forkOpt.isEmpty()) {
                continue;
            }
            String forkSource = forkOpt.get();
            String parallelId = "inferred:" + joinTarget;
            Set<String> laneStarts = adjacency.getOrDefault(forkSource, Set.of());
            Map<String, List<Incoming>> assigned =
                    assignIncomingToLanes(laneStarts, incoming, adjacency, joinTarget);
            if (assigned.size() < 2) {
                continue;
            }
            Set<String> usedLaneStarts = new LinkedHashSet<>(assigned.keySet());
            forkGroups
                    .computeIfAbsent(parallelId, k -> new HashMap<>())
                    .put(forkSource, usedLaneStarts);
            joinGroups
                    .computeIfAbsent(parallelId, k -> new HashMap<>())
                    .put(joinTarget, List.copyOf(incoming));
        }
        return new ForkJoinGroups(forkGroups, joinGroups);
    }

    /**
     * Collect join targets already covered by explicit parallelBranchId marks.
     *
     * @param marked explicit fork/join groups
     * @return join target component ids
     */
    private static Set<String> markedJoinTargets(ForkJoinGroups marked) {
        Set<String> out = new HashSet<>();
        for (Map<String, List<Incoming>> byTarget : marked.joinGroups().values()) {
            out.addAll(byTarget.keySet());
        }
        return out;
    }

    /**
     * Group unmarked incoming edges by target component id.
     *
     * @param connections IR connections
     * @return target id to unmarked Incoming list
     */
    private static Map<String, List<Incoming>> collectIncomingByTarget(
            List<Map<String, Object>> connections) {
        Map<String, List<Incoming>> incomingByTarget = new LinkedHashMap<>();
        for (Map<String, Object> connection : connections) {
            Map<String, Object> sourceInfo = mapOf(connection.get("source"));
            Map<String, Object> targetInfo = mapOf(connection.get("target"));
            String source = componentId(sourceInfo);
            String target = componentId(targetInfo);
            if (source.isEmpty() || target.isEmpty()) {
                continue;
            }
            if (source.endsWith("_input") || target.endsWith("_output")) {
                continue;
            }
            // Only consider unmarked join edges for inference candidates.
            if (!splitParallelBranchIds(text(targetInfo.get("parallelBranchId"))).isEmpty()) {
                continue;
            }
            String branchId = blankToOptional(text(sourceInfo.get("branchId"))).orElse(null);
            incomingByTarget
                    .computeIfAbsent(target, k -> new ArrayList<>())
                    .add(new Incoming(source, branchId));
        }
        return incomingByTarget;
    }

    /**
     * Sources that fan out with {@code branchId} (conditional if/else). Those are exclusive
     * multi-choice edges, not parallel lanes — must not become inferred fork candidates.
     *
     * @param connections IR connections
     * @return component ids that emit at least one branchId edge
     */
    private static Set<String> sourcesWithBranchIdEdges(List<Map<String, Object>> connections) {
        Set<String> sources = new HashSet<>();
        for (Map<String, Object> connection : connections) {
            Map<String, Object> sourceInfo = mapOf(connection.get("source"));
            String source = componentId(sourceInfo);
            if (source.isEmpty()) {
                continue;
            }
            if (!text(sourceInfo.get("branchId")).isEmpty()) {
                sources.add(source);
            }
        }
        return sources;
    }

    /**
     * Prefer jiuwen.start when several forks cover the join; otherwise the covering fork with the
     * smallest component id (stable across HashMap iteration order).
     *
     * <p>Skips sources that fan out with {@code branchId} (conditional branch, not parallel).
     *
     * @param incoming unmarked Incoming edges into the join
     * @param adjacency forward adjacency
     * @param joinTarget join component id
     * @param nodeById component id to IR node
     * @param branchFanOutSources sources with conditional branchId fan-out
     * @return covering fork source id, or empty
     */
    private static Optional<String> findCoveringFork(
            List<Incoming> incoming,
            Map<String, Set<String>> adjacency,
            String joinTarget,
            Map<String, Map<String, Object>> nodeById,
            Set<String> branchFanOutSources) {
        List<String> covering = new ArrayList<>();
        for (Map.Entry<String, Set<String>> fe : adjacency.entrySet()) {
            if (fe.getValue().size() < 2) {
                continue;
            }
            if (branchFanOutSources.contains(fe.getKey())) {
                continue;
            }
            Map<String, List<Incoming>> assigned =
                    assignIncomingToLanes(fe.getValue(), incoming, adjacency, joinTarget);
            if (!coversAllIncoming(assigned, incoming)) {
                continue;
            }
            covering.add(fe.getKey());
        }
        if (covering.isEmpty()) {
            return Optional.empty();
        }
        covering.sort(Comparator.naturalOrder());
        for (String candidate : covering) {
            if (isStartType(nodeType(nodeById, candidate))) {
                return Optional.of(candidate);
            }
        }
        return Optional.of(covering.get(0));
    }

    /**
     * Returns whether lane assignment covers every incoming edge with at least two lanes.
     *
     * @param assigned lane start to Incoming terminals
     * @param incoming all Incoming edges that must be covered
     * @return true when coverage is complete
     */
    private static boolean coversAllIncoming(
            Map<String, List<Incoming>> assigned, List<Incoming> incoming) {
        if (assigned.size() < 2) {
            return false;
        }
        Set<Incoming> covered = new HashSet<>();
        for (List<Incoming> terminals : assigned.values()) {
            covered.addAll(terminals);
        }
        return covered.containsAll(incoming);
    }

    /**
     * Merge explicit marks with inferred groups; explicit parallelId wins on collision.
     *
     * @param marked explicit fork/join groups
     * @param inferred inferred fork/join groups
     * @return merged ForkJoinGroups
     */
    private static ForkJoinGroups mergeForkJoinGroups(ForkJoinGroups marked, ForkJoinGroups inferred) {
        Map<String, Map<String, Set<String>>> forkGroups = new HashMap<>();
        Map<String, Map<String, List<Incoming>>> joinGroups = new HashMap<>();
        copyForkGroups(forkGroups, marked.forkGroups());
        copyJoinGroups(joinGroups, marked.joinGroups());
        // Inferred ids never collide with Studio marks (prefix inferred:); still skip if parallelId
        // already present.
        for (Map.Entry<String, Map<String, Set<String>>> e : inferred.forkGroups().entrySet()) {
            forkGroups.putIfAbsent(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Map<String, List<Incoming>>> e : inferred.joinGroups().entrySet()) {
            joinGroups.putIfAbsent(e.getKey(), e.getValue());
        }
        return new ForkJoinGroups(forkGroups, joinGroups);
    }

    /**
     * Deep-copy fork group maps into dest.
     *
     * @param dest destination fork groups
     * @param src source fork groups
     */
    private static void copyForkGroups(
            Map<String, Map<String, Set<String>>> dest,
            Map<String, Map<String, Set<String>>> src) {
        for (Map.Entry<String, Map<String, Set<String>>> e : src.entrySet()) {
            Map<String, Set<String>> forks = new HashMap<>();
            for (Map.Entry<String, Set<String>> fe : e.getValue().entrySet()) {
                forks.put(fe.getKey(), new LinkedHashSet<>(fe.getValue()));
            }
            dest.put(e.getKey(), forks);
        }
    }

    /**
     * Deep-copy join group maps into dest.
     *
     * @param dest destination join groups
     * @param src source join groups
     */
    private static void copyJoinGroups(
            Map<String, Map<String, List<Incoming>>> dest,
            Map<String, Map<String, List<Incoming>>> src) {
        for (Map.Entry<String, Map<String, List<Incoming>>> e : src.entrySet()) {
            Map<String, List<Incoming>> joins = new HashMap<>();
            for (Map.Entry<String, List<Incoming>> je : e.getValue().entrySet()) {
                joins.put(je.getKey(), new ArrayList<>(je.getValue()));
            }
            dest.put(e.getKey(), joins);
        }
    }

    /**
     * Returns whether type is an Aggregation / aggregate node.
     *
     * @param type IR node type
     * @return true when aggregate family
     */
    private static boolean isAggregateType(String type) {
        if (type == null || type.isBlank()) {
            return false;
        }
        String nt = type.trim().toLowerCase(Locale.ROOT);
        return "jiuwen.aggregation".equals(nt)
                || "jiuwen.aggregate".equals(nt)
                || "jiuwen.flowaggregate".equals(nt);
    }

    /**
     * Returns whether type is a start node.
     *
     * @param type IR node type
     * @return true when jiuwen.start
     */
    private static boolean isStartType(String type) {
        if (type == null || type.isBlank()) {
            return false;
        }
        return "jiuwen.start".equalsIgnoreCase(type.trim());
    }

    /**
     * Resolve IR node type string for a component id.
     *
     * @param nodeById component id to IR node
     * @param id component id
     * @return type string, or empty when missing
     */
    private static String nodeType(Map<String, Map<String, Object>> nodeById, String id) {
        Map<String, Object> node = nodeById.get(id);
        return node == null ? "" : text(node.get("type"));
    }

    /**
     * Args for materializing one join.
     *
     * @param plan ParallelJoinPlan value
     * @param parallelId String value
     * @param joinTarget String value
     * @param incomingEdges List&lt;Incoming&gt; value
     * @param forks Map&lt;String, Set&lt;String&gt;&gt; value
     * @param adjacency Map&lt;String, Set&lt;String&gt;&gt; value
     * @param nodeById component id to IR node (fork preference)
     */
    private record MaterializeJoinArgs(
            ParallelJoinPlan plan,
            String parallelId,
            String joinTarget,
            List<Incoming> incomingEdges,
            Map<String, Set<String>> forks,
            Map<String, Set<String>> adjacency,
            Map<String, Map<String, Object>> nodeById) {}

    /**
     * materialize joins.
     *
     * <p>Join edges that list several parallel ids (nested export) are merged per join target so
     * one wait-all barrier set is built; fork maps for those ids are unioned and the covering fork
     * that includes all incomings is preferred ({@code jiuwen.start} when present).
     *
     * @param plan ParallelJoinPlan value
     * @param groups ForkJoinGroups value
     * @param adjacency Map&lt;String, Set&lt;String&gt;&gt; value
     * @param nodeById component id to IR node
     */
    private static void materializeJoins(
            ParallelJoinPlan plan,
            ForkJoinGroups groups,
            Map<String, Set<String>> adjacency,
            Map<String, Map<String, Object>> nodeById) {
        Map<String, LinkedHashSet<String>> parallelIdsByTarget = new LinkedHashMap<>();
        Map<String, List<Incoming>> incomingByTarget = new LinkedHashMap<>();
        collectJoinsByTarget(groups, parallelIdsByTarget, incomingByTarget);
        for (Map.Entry<String, List<Incoming>> te : incomingByTarget.entrySet()) {
            String joinTarget = te.getKey();
            Set<String> parallelIds = parallelIdsByTarget.getOrDefault(joinTarget, new LinkedHashSet<>());
            Map<String, Set<String>> forks = unionForks(groups.forkGroups(), parallelIds);
            if (forks.isEmpty()) {
                continue;
            }
            String parallelId = canonicalParallelId(parallelIds);
            materializeOneJoin(
                    new MaterializeJoinArgs(
                            plan, parallelId, joinTarget, te.getValue(), forks, adjacency, nodeById));
        }
    }

    /**
     * Flatten join groups into per-target parallel-id sets and incoming lists.
     *
     * @param groups marked/inferred fork-join groups
     * @param parallelIdsByTarget join target → parallel ids that mention it
     * @param incomingByTarget join target → deduped Incoming edges
     */
    private static void collectJoinsByTarget(
            ForkJoinGroups groups,
            Map<String, LinkedHashSet<String>> parallelIdsByTarget,
            Map<String, List<Incoming>> incomingByTarget) {
        for (Map.Entry<String, Map<String, List<Incoming>>> pe : groups.joinGroups().entrySet()) {
            String parallelId = pe.getKey();
            for (Map.Entry<String, List<Incoming>> te : pe.getValue().entrySet()) {
                String joinTarget = te.getKey();
                parallelIdsByTarget.computeIfAbsent(joinTarget, k -> new LinkedHashSet<>()).add(parallelId);
                List<Incoming> bucket =
                        incomingByTarget.computeIfAbsent(joinTarget, k -> new ArrayList<>());
                for (Incoming incoming : te.getValue()) {
                    addIncomingUnique(bucket, incoming);
                }
            }
        }
    }

    /**
     * Union fork maps for the given parallel ids.
     *
     * @param forkGroups parallel id → fork source → lane starts
     * @param parallelIds ids whose forks should be merged
     * @return fork source → lane starts
     */
    private static Map<String, Set<String>> unionForks(
            Map<String, Map<String, Set<String>>> forkGroups, Set<String> parallelIds) {
        Map<String, Set<String>> forks = new HashMap<>();
        for (String parallelId : parallelIds) {
            Map<String, Set<String>> one = forkGroups.getOrDefault(parallelId, Map.of());
            for (Map.Entry<String, Set<String>> fe : one.entrySet()) {
                forks.computeIfAbsent(fe.getKey(), k -> new LinkedHashSet<>()).addAll(fe.getValue());
            }
        }
        return forks;
    }

    /**
     * Stable parallel id for done-node naming when several ids were merged.
     *
     * @param parallelIds atomic ids for one join target
     * @return single id, or comma-joined sorted ids
     */
    private static String canonicalParallelId(Set<String> parallelIds) {
        if (parallelIds == null || parallelIds.isEmpty()) {
            return "unknown";
        }
        if (parallelIds.size() == 1) {
            return parallelIds.iterator().next();
        }
        List<String> sorted = new ArrayList<>(parallelIds);
        sorted.sort(Comparator.naturalOrder());
        return String.join(PARALLEL_ID_SEPARATOR, sorted);
    }

    private static void materializeOneJoin(MaterializeJoinArgs args) {
        List<LaneCandidate> laneCandidates =
                collectLaneCandidates(
                        args.forks(), args.incomingEdges(), args.adjacency(), args.joinTarget());
        if (laneCandidates.size() < 2) {
            return;
        }
        Optional<String> forkOpt =
                selectCoveringForkSource(laneCandidates, args.incomingEdges(), args.nodeById());
        if (forkOpt.isEmpty()) {
            return;
        }
        String firstFork = forkOpt.get();
        List<LaneCandidate> selected =
                laneCandidates.stream().filter(c -> firstFork.equals(c.forkSource())).toList();
        if (selected.size() < 2) {
            return;
        }
        List<Lane> lanes = new ArrayList<>();
        for (LaneCandidate c : selected) {
            String laneKey = sanitize(c.laneStart());
            String doneNode = "_parallel_done__"
                    + sanitize(args.parallelId())
                    + "__"
                    + sanitize(args.joinTarget())
                    + "__"
                    + laneKey;
            Set<Incoming> terminals = Set.copyOf(c.terminals());
            lanes.add(new Lane(laneKey, c.laneStart(), doneNode, terminals));
            for (Incoming terminal : terminals) {
                args.plan()
                        .terminalToDone
                        .put(
                                new EdgeKey(terminal.source(), args.joinTarget(), terminal.branchId()),
                                doneNode);
            }
        }
        args.plan()
                .joins
                .put(
                        new JoinKey(args.parallelId(), args.joinTarget()),
                        new JoinSpec(args.parallelId(), firstFork, args.joinTarget(), List.copyOf(lanes)));
    }

    /**
     * Prefer a fork that covers every incoming edge with ≥2 lanes; start nodes win, else smallest id.
     *
     * @param candidates lane candidates from all fork sources
     * @param incoming all Incoming edges into the join
     * @param nodeById component id to IR node
     * @return selected fork source, or empty
     */
    private static Optional<String> selectCoveringForkSource(
            List<LaneCandidate> candidates,
            List<Incoming> incoming,
            Map<String, Map<String, Object>> nodeById) {
        Map<String, List<LaneCandidate>> byFork = new LinkedHashMap<>();
        for (LaneCandidate candidate : candidates) {
            byFork.computeIfAbsent(candidate.forkSource(), k -> new ArrayList<>()).add(candidate);
        }
        List<String> covering = new ArrayList<>();
        for (Map.Entry<String, List<LaneCandidate>> e : byFork.entrySet()) {
            if (e.getValue().size() < 2) {
                continue;
            }
            Set<Incoming> covered = new HashSet<>();
            for (LaneCandidate candidate : e.getValue()) {
                covered.addAll(candidate.terminals());
            }
            if (covered.containsAll(incoming)) {
                covering.add(e.getKey());
            }
        }
        if (covering.isEmpty()) {
            // Legacy single-group path: keep first fork that already has ≥2 lane candidates.
            for (String forkSource : byFork.keySet()) {
                if (byFork.get(forkSource).size() >= 2) {
                    return Optional.of(forkSource);
                }
            }
            return Optional.empty();
        }
        covering.sort(Comparator.naturalOrder());
        Map<String, Map<String, Object>> nodes = nodeById == null ? Map.of() : nodeById;
        for (String candidate : covering) {
            if (isStartType(nodeType(nodes, candidate))) {
                return Optional.of(candidate);
            }
        }
        return Optional.of(covering.get(0));
    }

    /**
     * collect lane candidates.
     *
     * @param forks Map<String, Set<String>> value
     * @param incomingEdges List<Incoming> value
     * @param adjacency Map<String, Set<String>> value
     * @param joinTarget String value
     * @return List<LaneCandidate> result
     */
    private static List<LaneCandidate> collectLaneCandidates(
            Map<String, Set<String>> forks,
            List<Incoming> incomingEdges,
            Map<String, Set<String>> adjacency,
            String joinTarget) {
        List<LaneCandidate> laneCandidates = new ArrayList<>();
        for (Map.Entry<String, Set<String>> fe : forks.entrySet()) {
            Map<String, List<Incoming>> laneToTerminals =
                    assignIncomingToLanes(fe.getValue(), incomingEdges, adjacency, joinTarget);
            if (laneToTerminals.size() >= 2) {
                for (Map.Entry<String, List<Incoming>> le : laneToTerminals.entrySet()) {
                    laneCandidates.add(new LaneCandidate(fe.getKey(), le.getKey(), le.getValue()));
                }
            }
        }
        return laneCandidates;
    }

    private static Map<String, List<Incoming>> assignIncomingToLanes(
            Set<String> laneStarts,
            List<Incoming> incomingEdges,
            Map<String, Set<String>> adjacency,
            String joinTarget) {
        Map<String, List<Incoming>> laneToTerminals = new HashMap<>();
        for (Incoming incoming : incomingEdges) {
            String bestLane = bestLaneForIncoming(laneStarts, incoming, adjacency, joinTarget);
            if (bestLane != null) {
                laneToTerminals.computeIfAbsent(bestLane, k -> new ArrayList<>()).add(incoming);
            }
        }
        return laneToTerminals;
    }

    private static String bestLaneForIncoming(
            Set<String> laneStarts,
            Incoming incoming,
            Map<String, Set<String>> adjacency,
            String joinTarget) {
        OptionalInt bestDist = OptionalInt.empty();
        String bestLane = null;
        for (String laneStart : laneStarts) {
            OptionalInt distance =
                    shortestDistance(adjacency, laneStart, incoming.source(), Set.of(joinTarget));
            if (distance.isEmpty()) {
                continue;
            }
            if (bestDist.isEmpty() || distance.getAsInt() < bestDist.getAsInt()) {
                bestDist = distance;
                bestLane = laneStart;
            }
        }
        return bestLane;
    }

    /**
     * build adjacency.
     *
     * @param connections List<Map<String, Object>> value
     * @param nodeById Map<String, Map<String, Object>> value
     * @return Set<String>> result
     */
    private static Map<String, Set<String>> buildAdjacency(
            List<Map<String, Object>> connections, Map<String, Map<String, Object>> nodeById) {
        Map<String, Set<String>> adjacency = new HashMap<>();
        for (Map<String, Object> connection : connections) {
            String source = componentId(mapOf(connection.get("source")));
            String target = componentId(mapOf(connection.get("target")));
            if (!source.isEmpty() && !target.isEmpty()) {
                adjacency.computeIfAbsent(source, k -> new LinkedHashSet<>()).add(target);
            }
        }
        for (Map.Entry<String, Map<String, Object>> e : nodeById.entrySet()) {
            String type = text(e.getValue().get("type"));
            if ("jiuwen.loop".equalsIgnoreCase(type)) {
                adjacency.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).add(e.getKey() + "_input");
            }
        }
        return adjacency;
    }

    /**
     * shortest distance.
     *
     * @param adjacency Map<String, Set<String>> value
     * @param start String value
     * @param target String value
     * @param stopNodes Set<String> value
     * @return OptionalInt result
     */
    private static OptionalInt shortestDistance(
            Map<String, Set<String>> adjacency, String start, String target, Set<String> stopNodes) {
        if (Objects.equals(start, target)) {
            return OptionalInt.of(0);
        }
        Queue<Dist> queue = new ArrayDeque<>();
        queue.add(new Dist(start, 0));
        Set<String> visited = new HashSet<>();
        visited.add(start);
        while (!queue.isEmpty()) {
            Dist cur = queue.poll();
            if (cur == null) {
                break;
            }
            if (stopNodes.contains(cur.id()) && !cur.id().equals(start)) {
                continue;
            }
            OptionalInt found = stepDistance(adjacency, cur, target, visited, queue);
            if (found.isPresent()) {
                return found;
            }
        }
        return OptionalInt.empty();
    }

    private static OptionalInt stepDistance(
            Map<String, Set<String>> adjacency,
            Dist cur,
            String target,
            Set<String> visited,
            Queue<Dist> queue) {
        for (String next : adjacency.getOrDefault(cur.id(), Set.of())) {
            if (next.equals(target)) {
                return OptionalInt.of(cur.distance() + 1);
            }
            if (visited.add(next)) {
                queue.add(new Dist(next, cur.distance() + 1));
            }
        }
        return OptionalInt.empty();
    }

    /**
     * sanitize.
     *
     * @param value String value
     * @return String result
     */
    private static String sanitize(String value) {
        String s = NON_ID.matcher(value == null ? "" : value).replaceAll("_");
        s = s.replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "unknown" : s;
    }

    /**
     * component id.
     *
     * @param endpoint Map<String, Object> value
     * @return String result
     */
    private static String componentId(Map<String, Object> endpoint) {
        return text(endpoint.get("componentId"));
    }

    /**
     * text.
     *
     * @param o Object value
     * @return String result
     */
    private static String text(Object o) {
        if (o == null) {
            return "";
        }
        return String.valueOf(o).trim();
    }

    /**
     * blank to optional.
     *
     * @param s String value
     * @return Optional<String> result
     */
    private static Optional<String> blankToOptional(String s) {
        return s == null || s.isBlank() ? Optional.empty() : Optional.of(s);
    }

    /**
     * map of.
     *
     * @param raw Object value
     * @return Object> result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    /**
     * edge key.
     *
     * @param source String value
     * @param target String value
     * @param branchId String value
     * @return record result
     */
    private record EdgeKey(String source, String target, String branchId) {}

    /**
     * join key.
     *
     * @param parallelId String value
     * @param joinTarget String value
     * @return record result
     */
    private record JoinKey(String parallelId, String joinTarget) {}

    /**
     * incoming.
     *
     * @param source String value
     * @param branchId String value
     */
    public record Incoming(String source, String branchId) {}

    /**
     * lane candidate.
     *
     * @param forkSource String value
     * @param laneStart String value
     * @param terminals List<Incoming> value
     * @return record result
     */
    private record LaneCandidate(String forkSource, String laneStart, List<Incoming> terminals) {}

    /**
     * dist.
     *
     * @param id String value
     * @param distance int value
     * @return record result
     */
    private record Dist(String id, int distance) {}

    /**
     * lane.
     *
     * @param laneKey String value
     * @param laneStart String value
     * @param doneNode String value
     * @param terminals {@code Set<Incoming>} value
     */
    public record Lane(String laneKey, String laneStart, String doneNode, Set<Incoming> terminals) {}

    /**
     * join spec.
     *
     * @param parallelId String value
     * @param forkSource String value
     * @param joinTarget String value
     * @param lanes {@code List<Lane>} value
     */
    public record JoinSpec(String parallelId, String forkSource, String joinTarget, List<Lane> lanes) {}
}
