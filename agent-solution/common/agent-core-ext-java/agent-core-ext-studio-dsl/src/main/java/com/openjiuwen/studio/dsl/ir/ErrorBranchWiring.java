/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.component.BranchComponent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Materialize synthetic {@link BranchComponent} nodes for IR {@code @@} error-branch edges.
 *
 * <p>Aligns Python {@code IRConverter} {@code error_branch_groups}: group by source, register
 * {@code {src}_error_branch} with {@code ${src.result} ==/!= '1'} conditions, then
 * {@code add_connection(src, branch)}.
 *
 * @since 0.1.3
 */
public final class ErrorBranchWiring {
    private static final String AT_AT = "@@";
    private static final String ERROR_BRANCH_SUFFIX = "_error_branch";
    private static final String ERROR_LANE_IDX = "1";

    /**
     * Utility class — not instantiable.
     */
    private ErrorBranchWiring() {
        throw new AssertionError("utility class");
    }

    /**
     * Wire all {@code @@} error-branch groups onto {@code workflow}.
     *
     * @param workflow assembled workflow
     * @param connections IR connections list
     * @param componentById mutable component registry (receives synthetic branch nodes)
     */
    public static void wire(
            Workflow workflow,
            List<Map<String, Object>> connections,
            Map<String, WorkflowComponent> componentById) {
        if (workflow == null || connections == null || componentById == null) {
            return;
        }
        Map<String, List<BranchEdge>> groups = collectGroups(connections);
        for (Map.Entry<String, List<BranchEdge>> entry : groups.entrySet()) {
            wireOneGroup(workflow, componentById, entry.getKey(), entry.getValue());
        }
    }

    /**
     * Resolve {@code @@} branch condition — Python {@code _resolve_branch_condition} @@ arm.
     *
     * @param branchId IR branch id containing {@code @@}
     * @return expression string for {@link BranchComponent#addBranch}
     */
    public static String resolveAtAtCondition(String branchId) {
        if (branchId == null || !branchId.contains(AT_AT)) {
            return "True";
        }
        String[] parts = branchId.split(AT_AT, 2);
        if (parts.length != 2) {
            return "True";
        }
        String sourceId = parts[0];
        String idx = atAtLaneIndex(parts[1]);
        if (ERROR_LANE_IDX.equals(idx)) {
            return "${" + sourceId + ".result} == '1'";
        }
        return "${" + sourceId + ".result} != '1'";
    }

    /**
     * Whether {@code branchId} is the error lane ({@code @@} suffix index {@code 1}).
     *
     * @param branchId IR branch id
     * @return true when error lane
     */
    public static boolean isErrorLane(String branchId) {
        if (branchId == null || !branchId.contains(AT_AT)) {
            return false;
        }
        String[] parts = branchId.split(AT_AT, 2);
        if (parts.length != 2) {
            return false;
        }
        return ERROR_LANE_IDX.equals(atAtLaneIndex(parts[1]));
    }

    /**
     * Registration sort key — Python {@code _branch_registration_sort_key} for @@ lanes:
     * success ({@code idx != 1}) before error ({@code idx == 1}).
     *
     * @param branchId IR branch id
     * @return comparable sort key (lower first)
     */
    public static int registrationSortKey(String branchId) {
        return isErrorLane(branchId) ? 1 : 0;
    }

    private static Map<String, List<BranchEdge>> collectGroups(List<Map<String, Object>> connections) {
        Map<String, List<BranchEdge>> groups = new LinkedHashMap<>();
        for (Map<String, Object> connection : connections) {
            Optional<BranchEdge> edgeOpt = parseAtAtEdge(connection);
            if (edgeOpt.isEmpty()) {
                continue;
            }
            BranchEdge edge = edgeOpt.get();
            groups.computeIfAbsent(edge.src(), k -> new ArrayList<>()).add(edge);
        }
        return groups;
    }

    private static Optional<BranchEdge> parseAtAtEdge(Map<String, Object> connection) {
        if (connection == null) {
            return Optional.empty();
        }
        Map<String, Object> source = asMap(connection.get("source"));
        Map<String, Object> target = asMap(connection.get("target"));
        String branchId = stringOrEmpty(source.get("branchId")).strip();
        if (branchId.isEmpty() || !branchId.contains(AT_AT)) {
            return Optional.empty();
        }
        String src = stringOrEmpty(source.get("componentId")).strip();
        String tgt = stringOrEmpty(target.get("componentId")).strip();
        if (src.isEmpty() || tgt.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new BranchEdge(src, tgt, branchId));
    }

    private static void wireOneGroup(
            Workflow workflow,
            Map<String, WorkflowComponent> componentById,
            String srcId,
            List<BranchEdge> branches) {
        if (!componentById.containsKey(srcId)) {
            return;
        }
        List<BranchEdge> ordered = new ArrayList<>(branches);
        ordered.sort(Comparator.comparingInt(e -> registrationSortKey(e.branchId())));
        BranchComponent branchComp = new BranchComponent();
        for (BranchEdge edge : ordered) {
            if (!componentById.containsKey(edge.tgt())) {
                continue;
            }
            String condition = resolveAtAtCondition(edge.branchId());
            branchComp.addBranch(condition, edge.tgt(), edge.branchId());
        }
        String branchNodeId = srcId + ERROR_BRANCH_SUFFIX;
        Map<String, Object> inputsSchema =
                Map.of("userFields", Map.of("passthrough", "${" + srcId + "}"));
        workflow.addWorkflowComp(branchNodeId, branchComp, inputsSchema, null);
        componentById.put(branchNodeId, branchComp);
        workflow.addConnection(srcId, branchNodeId);
    }

    private static String atAtLaneIndex(String suffix) {
        if (suffix == null || suffix.isEmpty()) {
            return "0";
        }
        int underscore = suffix.indexOf('_');
        if (underscore < 0 || underscore + 1 >= suffix.length()) {
            return "0";
        }
        return suffix.substring(underscore + 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    private static String stringOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private record BranchEdge(String src, String tgt, String branchId) {}
}
