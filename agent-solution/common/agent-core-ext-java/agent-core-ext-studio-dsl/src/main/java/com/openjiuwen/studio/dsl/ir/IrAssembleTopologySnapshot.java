/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowSpec;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * FEAT-031 §4 assembly-fidelity snapshot: topology / edges / stream edges / cross-cutting /
 * modelNames / per-node configs projection. Topology fields compare to checked-in goldens;
 * {@link #nodeConfigs()} supports IR declaration fidelity without reflection.
 *
 * @since 0.1.1
 */
public final class IrAssembleTopologySnapshot {
    /**
     * mapper.
     */
    private static final ObjectMapper MAPPER =
            /**
             * object mapper.
             *
             * @return new result
             */
            new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final String workflowId;
    private final List<String> componentIds;
    private final String startId;
    private final String endId;
    private final List<List<String>> edges;
    private final List<List<String>> streamEdges;
    private final Map<String, Object> crossCutting;
    private final List<String> modelNames;
    private final boolean workflowStreaming;
    private final Map<String, Map<String, Object>> nodeConfigs;

    /**
     * Creates a new IrAssembleTopologySnapshot instance.
     *
     * @param workflowId String value
     * @param componentIds {@code List<String>} value
     * @param startId String value
     * @param endId String value
     * @param edges {@code List<List<String>>} value
     * @param streamEdges {@code List<List<String>>} value
     * @param crossCutting {@code Map<String, Object>} value
     * @param modelNames {@code List<String>} value
     * @param workflowStreaming boolean value
     * @param nodeConfigs per-component configs projection
     */
    public IrAssembleTopologySnapshot(
            String workflowId,
            List<String> componentIds,
            String startId,
            String endId,
            List<List<String>> edges,
            List<List<String>> streamEdges,
            Map<String, Object> crossCutting,
            List<String> modelNames,
            boolean workflowStreaming,
            Map<String, Map<String, Object>> nodeConfigs) {
        this.workflowId = workflowId == null ? "" : workflowId;
        this.componentIds = freezeList(componentIds);
        this.startId = startId == null ? "" : startId;
        this.endId = endId == null ? "" : endId;
        this.edges = freezePairs(edges);
        this.streamEdges = freezePairs(streamEdges);
        this.crossCutting =
                crossCutting == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(crossCutting));
        this.modelNames = freezeList(modelNames);
        this.workflowStreaming = workflowStreaming;
        this.nodeConfigs = freezeNodeConfigs(nodeConfigs);
    }

    /**
     * Creates a topology-only snapshot (empty nodeConfigs).
     *
     * @param workflowId String value
     * @param componentIds {@code List<String>} value
     * @param startId String value
     * @param endId String value
     * @param edges {@code List<List<String>>} value
     * @param streamEdges {@code List<List<String>>} value
     * @param crossCutting {@code Map<String, Object>} value
     * @param modelNames {@code List<String>} value
     * @param workflowStreaming boolean value
     */
    public IrAssembleTopologySnapshot(
            String workflowId,
            List<String> componentIds,
            String startId,
            String endId,
            List<List<String>> edges,
            List<List<String>> streamEdges,
            Map<String, Object> crossCutting,
            List<String> modelNames,
            boolean workflowStreaming) {
        this(
                workflowId,
                componentIds,
                startId,
                endId,
                edges,
                streamEdges,
                crossCutting,
                modelNames,
                workflowStreaming,
                Map.of());
    }

    /**
     * from.
     *
     * @param result IrAssembleResult value
     * @param irData {@code Map<String, Object>} value
     * @return IrAssembleTopologySnapshot result
     */
    public static IrAssembleTopologySnapshot from(IrAssembleResult result, Map<String, Object> irData) {
        if (result == null) {
            throw new IrAssembleException("IR_INVALID", "assemble result is null");
        }
        Workflow workflow = result.workflow();
        WorkflowSpec spec = readSpec(workflow);
        Set<String> comps = new LinkedHashSet<>(spec.getCompConfigs().keySet());
        List<String> startNodes = spec.getStartNodes();
        String startId = startNodes.isEmpty() ? "" : startNodes.get(0);
        String endId = readEndCompId(workflow);

        List<List<String>> edges = flattenEdgeMap(spec.getEdges());
        List<List<String>> streamEdges = flattenEdgeMap(spec.getStreamEdges());

        IrCrossCuttingConfig cc = result.crossCutting();
        Map<String, Object> ccOut = new LinkedHashMap<>();
        ccOut.put("workflowIoLogLevel", cc.workflowIoLogLevel());
        ccOut.put("workflowStreamEnabled", cc.workflowStreamEnabled());
        Map<String, Object> nodes = new TreeMap<>();
        for (IrCrossCuttingConfig.NodeCrossCutting n : cc.nodes().values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ioLogLevel", n.ioLogLevel());
            row.put("streamEnabled", n.streamEnabled());
            if (!n.pythonConfig().isEmpty()) {
                row.put("pythonConfigKeys", new ArrayList<>(n.pythonConfig().keySet()));
            }
            nodes.put(n.nodeId(), row);
        }
        ccOut.put("nodes", nodes);

        List<String> modelNames = new ArrayList<>(IrModelMapping.collectModelNames(irData));
        Collections.sort(modelNames);

        List<String> componentIds = new ArrayList<>(comps);
        Collections.sort(componentIds);

        return new IrAssembleTopologySnapshot(
                stringOr(irData == null ? null : irData.get("workflowId"), result.crossCutting().workflowId()),
                componentIds,
                startId,
                endId,
                edges,
                streamEdges,
                ccOut,
                modelNames,
                readStreamingFlag(workflow),
                result.nodeConfigs());
    }

    /**
     * to map.
     *
     * @return Object> result
     */
    public Map<String, Object> toMap() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "1");
        root.put("workflowId", workflowId);
        root.put("componentIds", componentIds);
        root.put("startId", startId);
        root.put("endId", endId);
        root.put("edges", edges);
        root.put("streamEdges", streamEdges);
        root.put("workflowStreaming", workflowStreaming);
        root.put("crossCutting", crossCutting);
        root.put("modelNames", modelNames);
        return root;
    }

    /**
     * to json.
     *
     * @return String result
     */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(toMap());
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot serialize topology snapshot", e);
        }
    }

    /**
     * from json.
     *
     * @param json String value
     * @return IrAssembleTopologySnapshot result
     */
    public static IrAssembleTopologySnapshot fromJson(String json) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = MAPPER.readValue(json, Map.class);
            return fromMap(m);
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot parse topology golden JSON", e);
        }
    }

    /**
     * from map.
     *
     * @param m {@code Map<String, Object>} value
     * @return IrAssembleTopologySnapshot result
     */
    @SuppressWarnings("unchecked")
    public static IrAssembleTopologySnapshot fromMap(Map<String, Object> m) {
        if (m == null) {
            throw new IrAssembleException("IR_INVALID", "golden map is null");
        }
        List<String> comps = castStringList(m.get("componentIds"));
        List<List<String>> edges = castPairList(m.get("edges"));
        List<List<String>> streamEdges = castPairList(m.get("streamEdges"));
        List<String> models = castStringList(m.get("modelNames"));
        Map<String, Object> cc =
                m.get("crossCutting") instanceof Map<?, ?> raw
                        ? (Map<String, Object>) raw
                        : Map.of();
        boolean streaming = Boolean.TRUE.equals(m.get("workflowStreaming"));
        return new IrAssembleTopologySnapshot(
                stringOr(m.get("workflowId"), ""),
                comps,
                stringOr(m.get("startId"), ""),
                stringOr(m.get("endId"), ""),
                edges,
                streamEdges,
                cc,
                models,
                streaming);
    }

    /**
     * diff.
     *
     * @param expected IrAssembleTopologySnapshot value
     * @return {@code List<String>} result
     */
    public List<String> diff(IrAssembleTopologySnapshot expected) {
        List<String> diffs = new ArrayList<>();
        if (expected == null) {
            diffs.add("expected snapshot is null");
            return diffs;
        }
        cmp(diffs, "workflowId", workflowId, expected.workflowId);
        cmp(diffs, "startId", startId, expected.startId);
        cmp(diffs, "endId", endId, expected.endId);
        cmp(diffs, "workflowStreaming", workflowStreaming, expected.workflowStreaming);
        cmp(diffs, "componentIds", componentIds, expected.componentIds);
        cmp(diffs, "edges", edges, expected.edges);
        cmp(diffs, "streamEdges", streamEdges, expected.streamEdges);
        cmp(diffs, "modelNames", modelNames, expected.modelNames);
        cmp(diffs, "crossCutting", normalizeCc(crossCutting), normalizeCc(expected.crossCutting));
        return diffs;
    }

    /**
     * workflow id.
     *
     * @return String result
     */
    public String workflowId() {
        return workflowId;
    }

    /**
     * component ids.
     *
     * @return {@code List<String>} result
     */
    public List<String> componentIds() {
        return componentIds;
    }

    /**
     * start id.
     *
     * @return String result
     */
    public String startId() {
        return startId;
    }

    /**
     * end id.
     *
     * @return String result
     */
    public String endId() {
        return endId;
    }

    /**
     * edges.
     *
     * @return {@code List<List<String>>} result
     */
    public List<List<String>> edges() {
        return edges;
    }

    /**
     * stream edges.
     *
     * @return {@code List<List<String>>} result
     */
    public List<List<String>> streamEdges() {
        return streamEdges;
    }

    /**
     * Cross-cutting fields captured on the topology snapshot.
     *
     * @return unmodifiable cross-cutting map
     */
    public Map<String, Object> crossCutting() {
        return crossCutting;
    }

    /**
     * model names.
     *
     * @return {@code List<String>} result
     */
    public List<String> modelNames() {
        return modelNames;
    }

    /**
     * workflow streaming.
     *
     * @return boolean result
     */
    public boolean workflowStreaming() {
        return workflowStreaming;
    }

    /**
     * Per-component assembled configs projection (redacted).
     *
     * @return unmodifiable map keyed by component id
     */
    public Map<String, Map<String, Object>> nodeConfigs() {
        return nodeConfigs;
    }

    /**
     * normalize cc.
     *
     * @param cc Map<String, Object> value
     * @return Object> result
     */
    private static Map<String, Object> normalizeCc(Map<String, Object> cc) {
        // TreeMap stringify for stable compare of nested maps
        try {
            return MAPPER.readValue(MAPPER.writeValueAsString(cc), Map.class);
        } catch (IOException e) {
            return cc;
        }
    }

    /**
     * cmp.
     *
     * @param diffs List<String> value
     * @param field String value
     * @param a Object value
     * @param b Object value
     */
    private static void cmp(List<String> diffs, String field, Object a, Object b) {
        if (!Objects.equals(a, b)) {
            diffs.add(field + ": actual=" + a + " expected=" + b);
        }
    }

    /**
     * flatten edge map.
     *
     * @param map Map<String, List<String>> value
     * @return List<List<String>> result
     */
    private static List<List<String>> flattenEdgeMap(Map<String, List<String>> map) {
        List<List<String>> out = new ArrayList<>();
        if (map == null) {
            return out;
        }
        List<String> sources = new ArrayList<>(map.keySet());
        Collections.sort(sources);
        for (String src : sources) {
            List<String> tgts = new ArrayList<>(map.getOrDefault(src, List.of()));
            Collections.sort(tgts);
            for (String tgt : tgts) {
                out.add(List.of(src, tgt));
            }
        }
        return out;
    }

    /**
     * read spec.
     *
     * @param workflow Workflow value
     * @return WorkflowSpec result
     */
    private static WorkflowSpec readSpec(Workflow workflow) {
        try {
            Field internalField = Workflow.class.getDeclaredField("internal");
            internalField.setAccessible(true);
            Object raw = internalField.get(workflow);
            if (!(raw instanceof BaseWorkflow internal)) {
                throw new IrAssembleException("IR_INVALID", "cannot read WorkflowSpec");
            }
            return internal.getConfig().getSpec();
        } catch (ReflectiveOperationException e) {
            throw new IrAssembleException("IR_INVALID", "cannot read WorkflowSpec", e);
        }
    }

    /**
     * read end comp id.
     *
     * @param workflow Workflow value
     * @return String result
     */
    private static String readEndCompId(Workflow workflow) {
        try {
            Field f = Workflow.class.getDeclaredField("endCompId");
            f.setAccessible(true);
            Object v = f.get(workflow);
            return v == null ? "" : String.valueOf(v);
        } catch (ReflectiveOperationException e) {
            return "";
        }
    }

    /**
     * read streaming flag.
     *
     * @param workflow Workflow value
     * @return boolean result
     */
    private static boolean readStreamingFlag(Workflow workflow) {
        try {
            Field f = Workflow.class.getDeclaredField("isStreaming");
            f.setAccessible(true);
            return f.getBoolean(workflow);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * freeze list.
     *
     * @param in List<String> value
     * @return List<String> result
     */
    private static List<String> freezeList(List<String> in) {
        if (in == null || in.isEmpty()) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(in));
    }

    /**
     * freeze node configs.
     *
     * @param in Map value
     * @return frozen map
     */
    private static Map<String, Map<String, Object>> freezeNodeConfigs(
            Map<String, Map<String, Object>> in) {
        if (in == null || in.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (Map.Entry<String, Map<String, Object>> e : in.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            out.put(e.getKey(), e.getValue());
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * freeze pairs.
     *
     * @param in List<List<String>> value
     * @return List<List<String>> result
     */
    private static List<List<String>> freezePairs(List<List<String>> in) {
        if (in == null || in.isEmpty()) {
            return List.of();
        }
        List<List<String>> out = new ArrayList<>();
        for (List<String> p : in) {
            out.add(List.copyOf(p));
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * cast string list.
     *
     * @param o Object value
     * @return List<String> result
     */
    @SuppressWarnings("unchecked")
    private static List<String> castStringList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object e : list) {
            if (e != null) {
                out.add(String.valueOf(e));
            }
        }
        return out;
    }

    /**
     * cast pair list.
     *
     * @param o Object value
     * @return List<List<String>> result
     */
    @SuppressWarnings("unchecked")
    private static List<List<String>> castPairList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<List<String>> out = new ArrayList<>();
        for (Object e : list) {
            if (e instanceof List<?> pair && pair.size() >= 2) {
                out.add(List.of(String.valueOf(pair.get(0)), String.valueOf(pair.get(1))));
            }
        }
        return out;
    }

    /**
     * string or.
     *
     * @param o Object value
     * @param fallback String value
     * @return String result
     */
    private static String stringOr(Object o, String fallback) {
        if (o == null) {
            return fallback == null ? "" : fallback;
        }
        String s = String.valueOf(o);
        return s.isBlank() ? (fallback == null ? "" : fallback) : s;
    }
}
