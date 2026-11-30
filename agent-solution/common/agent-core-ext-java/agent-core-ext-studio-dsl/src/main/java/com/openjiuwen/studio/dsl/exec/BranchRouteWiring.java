/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.exec;

import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowIntentDetectionNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wire IR branch / intentDetection connections onto node routers (Python
 * {@code IRConverter._add_branch_connections_with_default_last}).
 *
 * <p>Must run <em>before</em> {@code workflow.addWorkflowComp} so
 * {@code addConditionalEdges} sees a populated router. Do not also
 * {@code addConnection} from the branch source to every target.
 *
 * @since 2026-09-03
 */
public final class BranchRouteWiring {
    private static final Pattern BRANCH_INDEX = Pattern.compile("branch_(\\d+)");
    private static final Pattern ELSE_IF_INDEX = Pattern.compile("-elseIf-(\\d+)$");

    /** Registration tier: declared / pattern conditional branches. */
    private static final int TIER_CONDITIONAL = 0;

    /** Registration tier: error lanes ({@code -errorBranch} / {@code @@} index 1). */
    private static final int TIER_ERROR = 1;

    /** Registration tier: default lanes. */
    private static final int TIER_DEFAULT = 2;

    /** Registration tier: unrecognized ids — default-tier fallbacks, sorted last. */
    private static final int TIER_UNRECOGNIZED = 3;

    /**
     * Utility class — not instantiable.
     */
    private BranchRouteWiring() {
        throw new AssertionError("utility class");
    }

    /**
     * Register all branch edges leaving {@code sourceId} onto a branch or intent node.
     *
     * <p>Routes are registered in {@link #registrationOrder(String, Map)} — the Python
     * {@code IRConverter._branch_registration_sort_key} full order derived from
     * {@code configs.branches}.
     *
     * @param component branch / intent component
     * @param sourceId source component id
     * @param connections IR connections list
     * @param configs source node configs (carrying the {@code branches} declaration)
     */
    public static void registerRoutes(
            WorkflowComponent component,
            String sourceId,
            List<Map<String, Object>> connections,
            Map<String, Object> configs) {
        if (component == null || sourceId == null || connections == null) {
            return;
        }
        Map<String, List<String>> byBranch = groupTargets(sourceId, connections);
        List<String> ordered = new ArrayList<>(byBranch.keySet());
        ordered.sort(registrationOrder(sourceId, configs));
        for (String branchId : ordered) {
            List<String> targets = byBranch.get(branchId);
            if (component instanceof FlowBranchNode branch) {
                branch.registerRoute(branchId, targets);
            } else if (component instanceof FlowIntentDetectionNode intent) {
                // Python IRConverter._resolve_branch_condition(intent):
                //   ${sourceId.result} == "分类N"  (N from branch_N)
                String condition = intentBranchCondition(sourceId, branchId);
                Object target = targets.size() == 1 ? targets.get(0) : targets;
                intent.addBranch(condition, target, branchId);
            } else {
                return;
            }
        }
    }

    /**
     * Intent route condition aligned with Python {@code _resolve_branch_condition}.
     *
     * @param sourceId intent node id
     * @param branchId IR connection branchId (e.g. {@code branch_1})
     * @return expression for {@link com.openjiuwen.core.workflow.BranchRouter}
     */
    public static String intentBranchCondition(String sourceId, String branchId) {
        return "${" + sourceId + ".result} == \"" + intentBranchClass(branchId) + "\"";
    }

    /**
     * Map {@code branch_N} → {@code 分类N} (Python {@code _intent_branch_class}).
     *
     * @param branchId IR branch id
     * @return classification label compared against intent {@code result}
     */
    public static String intentBranchClass(String branchId) {
        if (branchId == null || branchId.isBlank()) {
            return "分类0";
        }
        Matcher m = BRANCH_INDEX.matcher(branchId);
        if (m.find()) {
            return "分类" + m.group(1);
        }
        return "分类0";
    }

    /**
     * Group connection targets by branchId for one source.
     *
     * @param sourceId source id
     * @param connections connections
     * @return branchId → targets
     */
    public static Map<String, List<String>> groupTargets(
            String sourceId, List<Map<String, Object>> connections) {
        Map<String, List<String>> byBranch = new LinkedHashMap<>();
        for (Map<String, Object> c : connections) {
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            String src = str(source.get("componentId"));
            String tgt = str(target.get("componentId"));
            String branchId = str(source.get("branchId"));
            if (!sourceId.equals(src) || tgt.isBlank() || branchId.isBlank()) {
                continue;
            }
            byBranch.computeIfAbsent(branchId, k -> new ArrayList<>()).add(tgt);
        }
        return byBranch;
    }

    /**
     * True when this connection is a conditional branch edge (has branchId).
     *
     * @param connection IR connection
     * @return whether branch edge
     */
    public static boolean isBranchEdge(Map<String, Object> connection) {
        if (connection == null) {
            return false;
        }
        String branchId = str(mapOf(connection.get("source")).get("branchId"));
        return !branchId.isBlank();
    }

    /**
     * Comparator that orders branch ids for router registration — Python
     * {@code IRConverter._branch_registration_sort_key} plus the #406 M3 rule for
     * unrecognized ids.
     *
     * <p>Full order: (0) declared conditional branches in {@code configs.branches}
     * declaration order — an undeclared {@code -if} ranks 0 and {@code -elseIf-N}
     * ranks N, ties keep connection order; (1) error lanes
     * ({@link #isErrorBranchId(String, String)}); (2) default lanes; (3) every other
     * (unrecognized) branch id last — those are default-tier fallbacks and must never
     * pre-empt a real condition (#406 M3).
     *
     * @param sourceId source component id
     * @param configs source node configs (carrying {@code branches}); null-safe
     * @return comparator over branch ids
     */
    public static Comparator<String> registrationOrder(String sourceId, Map<String, Object> configs) {
        return (a, b) -> {
            int[] keyA = registrationSortKey(sourceId, configs, a);
            int[] keyB = registrationSortKey(sourceId, configs, b);
            return keyA[0] != keyB[0]
                    ? Integer.compare(keyA[0], keyB[0])
                    : Integer.compare(keyA[1], keyB[1]);
        };
    }

    /**
     * Sort key of one branch id: {@code [tier, index]}.
     *
     * @param sourceId source component id
     * @param configs source node configs
     * @param branchId branch id
     * @return tier (0 conditional / 1 error / 2 default / 3 unrecognized) and index
     */
    static int[] registrationSortKey(String sourceId, Map<String, Object> configs, String branchId) {
        if (branchId == null) {
            return new int[] {TIER_UNRECOGNIZED, 0};
        }
        if (isDefaultBranchId(branchId)) {
            return new int[] {TIER_DEFAULT, 0};
        }
        if (isErrorBranchId(sourceId, branchId)) {
            return new int[] {TIER_ERROR, 0};
        }
        if (isDeclaredOrPatterned(sourceId, branchId, configs)) {
            return new int[] {TIER_CONDITIONAL, branchConnectionIndex(sourceId, branchId, configs)};
        }
        return new int[] {TIER_UNRECOGNIZED, 0};
    }

    /**
     * Whether the branch id is declared in {@code configs.branches} or matches the
     * {@code -if} / {@code -elseIf-N} pattern (Python
     * {@code _branch_connection_sort_key} pre-check).
     *
     * @param sourceId source component id
     * @param branchId branch id
     * @param configs source node configs
     * @return true when the id ranks in the conditional tier
     */
    static boolean isDeclaredOrPatterned(
            String sourceId, String branchId, Map<String, Object> configs) {
        String normalized = stripSourcePrefix(sourceId, branchId);
        for (String declared : declaredBranchIds(configs)) {
            if (branchId.equals(declared) || normalized.equals(declared)) {
                return true;
            }
        }
        return branchId.endsWith("-if")
                || "if".equals(normalized)
                || ELSE_IF_INDEX.matcher(branchId).find();
    }

    /**
     * Python {@code _branch_connection_sort_key}: declared branch index (raw id or the
     * {@code "{source}-"}-stripped suffix), else pattern index ({@code -if} → 0,
     * {@code -elseIf-N} → N), else {@code branches.size()}.
     *
     * @param sourceId source component id
     * @param branchId branch id
     * @param configs source node configs
     * @return conditional-tier index
     */
    static int branchConnectionIndex(String sourceId, String branchId, Map<String, Object> configs) {
        List<String> declared = declaredBranchIds(configs);
        String normalized = stripSourcePrefix(sourceId, branchId);
        for (int i = 0; i < declared.size(); i++) {
            if (branchId.equals(declared.get(i)) || normalized.equals(declared.get(i))) {
                return i;
            }
        }
        if (branchId.endsWith("-if") || "if".equals(normalized)) {
            return 0;
        }
        Matcher matcher = ELSE_IF_INDEX.matcher(branchId);
        if (matcher.find()) {
            return Integer.parseInt(matcher.group(1));
        }
        return declared.size();
    }

    /**
     * Declared branch ids from {@code configs.branches} in declaration order — same key
     * preference as {@code FlowBranchNode.parse} ({@code branchId} then {@code id}).
     *
     * @param configs source node configs
     * @return ordered declared ids (empty when absent)
     */
    static List<String> declaredBranchIds(Map<String, Object> configs) {
        List<String> out = new ArrayList<>();
        Object branches = configs == null ? null : configs.get("branches");
        if (branches instanceof List<?> list) {
            for (Object item : list) {
                addDeclaredBranchId(out, item);
            }
        }
        return out;
    }

    /**
     * Append one declared branch id — {@code branchId} key first, then {@code id} (same preference
     * as {@code FlowBranchNode.parse}); blank / absent ids are skipped.
     *
     * @param out mutable ordered id list
     * @param item one {@code configs.branches} entry
     */
    private static void addDeclaredBranchId(List<String> out, Object item) {
        if (item instanceof Map<?, ?> m) {
            Object id = m.get("branchId") != null ? m.get("branchId") : m.get("id");
            if (id != null && !String.valueOf(id).isBlank()) {
                out.add(String.valueOf(id));
            }
        }
    }

    /**
     * Strip the {@code "{sourceId}-"} prefix (Python {@code _branch_connection_sort_key}).
     *
     * @param sourceId source component id
     * @param branchId branch id
     * @return suffix after the source prefix, or the raw id
     */
    static String stripSourcePrefix(String sourceId, String branchId) {
        String prefix = sourceId == null ? "" : sourceId + "-";
        if (!prefix.isEmpty() && branchId != null && branchId.startsWith(prefix)) {
            return branchId.substring(prefix.length());
        }
        return branchId == null ? "" : branchId;
    }

    /**
     * Python {@code _is_error_branch_id}: {@code @@} variant (index {@code _1} is the
     * error lane), else the {@code "{sourceId}-"}-stripped suffix equals
     * {@code errorBranch} / the id ends with {@code errorBranch}.
     *
     * @param sourceId source component id
     * @param branchId branch id
     * @return true when the id is an error lane
     */
    public static boolean isErrorBranchId(String sourceId, String branchId) {
        if (branchId == null) {
            return false;
        }
        if (branchId.contains("@@")) {
            String suffix = branchId.split("@@", 2)[1];
            String idx = suffix.contains("_") ? suffix.split("_")[1] : "0";
            return "1".equals(idx);
        }
        String normalized = stripSourcePrefix(sourceId, branchId);
        return "errorBranch".equals(normalized)
                || branchId.endsWith("-errorBranch")
                || branchId.endsWith("errorBranch");
    }

    /**
     * Whether the branch id is a default lane — Python {@code _is_default_branch_id}
     * ({@code endswith("default")}); case-insensitive to stay consistent with
     * {@code FlowBranchNode.parse} default detection.
     *
     * @param branchId branch id
     * @return true when default
     */
    public static boolean isDefaultBranchId(String branchId) {
        return branchId != null && branchId.toLowerCase(Locale.ROOT).endsWith("default");
    }

    /**
     * Coerce IR map-like values.
     *
     * @param raw raw value
     * @return map (possibly empty)
     */
    private static Map<String, Object> mapOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    /**
     * Stringify nullable values.
     *
     * @param o value
     * @return string or empty when null
     */
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
