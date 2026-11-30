/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * FEAT-031 §4 assembly fidelity vs IR declaration (topology / connections / modelNames /
 * cross-cutting stream flags / per-node configs). Complements checked-in Python-aligned goldens.
 *
 * <p>Allowed config normalization: IR configs are parsed into the node-held executable view
 * ({@link IrNodeConfigExpectations}), then sensitive keys compared after redaction to
 * {@code <redacted>}; JSON number/integer types compared via Jackson tree equality.
 *
 * @since 0.1.1
 */
public final class IrDeclarationFidelity {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Creates a new IrDeclarationFidelity instance.
     */
    private IrDeclarationFidelity() {
        throw new AssertionError("no IrDeclarationFidelity instances");
    }

    /**
     * diff against ir.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param irData {@code Map<String, Object>} value
     * @return {@code List<String>} result
     */
    public static List<String> diffAgainstIr(IrAssembleTopologySnapshot snap, Map<String, Object> irData) {
        List<String> diffs = new ArrayList<>();
        if (snap == null || irData == null) {
            diffs.add("snapshot or irData is null");
            return diffs;
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components =
                irData.get("components") instanceof List<?> l
                        ? (List<Map<String, Object>>) (List<?>) l
                        : List.of();
        diffComponents(snap, components, diffs);
        diffConnections(snap, irData, components, diffs);
        diffModels(snap, irData, diffs);
        diffStreamFlags(snap, components, diffs);
        diffNodeConfigs(snap, components, diffs);
        return diffs;
    }

    /**
     * diff node configs against IR declaration via public snapshot projection.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param components IR components
     * @param diffs List<String> value
     */
    private static void diffNodeConfigs(
            IrAssembleTopologySnapshot snap,
            List<Map<String, Object>> components,
            List<String> diffs) {
        Map<String, Map<String, Object>> projected = snap.nodeConfigs();
        for (Map<String, Object> c : components) {
            if (c == null) {
                continue;
            }
            String id = str(c.get("id"));
            if (id.isBlank()) {
                continue;
            }
            String type = str(c.get("type"));
            Map<String, Object> irCfg = IrNodeConfigExpectations.expectedProjection(
                    type, mapOf(c.get("configs")), IrNodeDeclarations.of(c));
            Map<String, Object> got = projected.get(id);
            if (got == null) {
                diffs.add("nodeConfigs missing projection for " + id);
                continue;
            }
            if (!configTreesEqual(got, irCfg)) {
                diffs.add("nodeConfigs mismatch for " + id);
            }
        }
    }

    /**
     * Returns whether config trees equal after JSON normalize.
     *
     * @param a projected configs
     * @param b IR projected configs
     * @return true when equal
     */
    private static boolean configTreesEqual(Map<String, Object> a, Map<String, Object> b) {
        try {
            return MAPPER.readTree(MAPPER.writeValueAsString(a))
                    .equals(MAPPER.readTree(MAPPER.writeValueAsString(b)));
        } catch (IOException e) {
            return Objects.equals(a, b);
        }
    }

    /**
     * diff components.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param components List<Map<String, Object>> value
     * @param diffs List<String> value
     */
    private static void diffComponents(
            IrAssembleTopologySnapshot snap, List<Map<String, Object>> components, List<String> diffs) {
        Set<String> irIds = new java.util.LinkedHashSet<>();
        String irStart = "";
        String irEnd = "";
        for (Map<String, Object> c : components) {
            if (c == null) {
                continue;
            }
            String id = str(c.get("id"));
            String type = str(c.get("type"));
            if (id.isBlank()) {
                continue;
            }
            irIds.add(id);
            if (IrComponentFactory.isStart(type)) {
                irStart = id;
            }
            if (IrComponentFactory.isEnd(type)) {
                irEnd = id;
            }
        }
        for (String id : irIds) {
            if (!isLikelyLoopBodyOnly(id, components) && !snap.componentIds().contains(id)) {
                if (!isLoopBodyNode(id, components)) {
                    diffs.add("missing assembled component for IR id=" + id);
                }
            }
        }
        if (!irStart.isBlank() && !irStart.equals(snap.startId())) {
            diffs.add("startId: actual=" + snap.startId() + " ir=" + irStart);
        }
        if (!irEnd.isBlank() && !irEnd.equals(snap.endId())) {
            diffs.add("endId: actual=" + snap.endId() + " ir=" + irEnd);
        }
    }

    /**
     * diff connections.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param irData Map<String, Object> value
     * @param components List<Map<String, Object>> value
     * @param diffs List<String> value
     */
    private static void diffConnections(
            IrAssembleTopologySnapshot snap,
            Map<String, Object> irData,
            List<Map<String, Object>> components,
            List<String> diffs) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> connections =
                irData.get("connections") instanceof List<?> l
                        ? (List<Map<String, Object>>) (List<?>) l
                        : List.of();
        Set<String> assembled = edgeKeySet(snap.edges(), snap.streamEdges());
        for (Map<String, Object> c : connections) {
            if (c == null) {
                continue;
            }
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            String src = str(source.get("componentId"));
            String tgt = str(target.get("componentId"));
            String branchId = str(source.get("branchId"));
            if (src.isBlank() || tgt.isBlank()) {
                continue;
            }
            if (!str(target.get("parallelBranchId")).isBlank()) {
                continue;
            }
            if (!branchId.isBlank()) {
                continue;
            }
            String key = src + "->" + tgt;
            if (!assembled.contains(key)
                    && !isLoopBodyNode(src, components)
                    && !isLoopBodyNode(tgt, components)) {
                if (snap.componentIds().contains(src) && snap.componentIds().contains(tgt)) {
                    diffs.add("missing assembled edge for IR connection " + key);
                }
            }
        }
    }

    /**
     * diff models.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param irData Map<String, Object> value
     * @param diffs List<String> value
     */
    private static void diffModels(
            IrAssembleTopologySnapshot snap, Map<String, Object> irData, List<String> diffs) {
        Set<String> irModels = IrModelMapping.collectModelNames(irData);
        for (String m : irModels) {
            if (!snap.modelNames().contains(m)) {
                diffs.add("modelNames missing " + m);
            }
        }
    }

    /**
     * diff stream flags.
     *
     * @param snap IrAssembleTopologySnapshot value
     * @param components List<Map<String, Object>> value
     * @param diffs List<String> value
     */
    private static void diffStreamFlags(
            IrAssembleTopologySnapshot snap, List<Map<String, Object>> components, List<String> diffs) {
        for (Map<String, Object> c : components) {
            if (c == null) {
                continue;
            }
            String id = str(c.get("id"));
            Map<String, Object> cfg = mapOf(c.get("configs"));
            Object streamOut = cfg.get("isStreamOut");
            if (streamOut == null) {
                streamOut = cfg.get("is_stream_out");
            }
            boolean wantStream =
                    Boolean.TRUE.equals(streamOut)
                            || "true".equalsIgnoreCase(String.valueOf(streamOut));
            if (wantStream && IrComponentFactory.isEnd(str(c.get("type")))) {
                checkEndStreamFidelity(snap, id, diffs);
            }
        }
    }

    private static void checkEndStreamFidelity(
            IrAssembleTopologySnapshot snap, String id, List<String> diffs) {
        Object streaming = snap.toMap().get("workflowStreaming");
        if (!Boolean.TRUE.equals(streaming)) {
            diffs.add("workflowStreaming should be true when end isStreamOut (id=" + id + ")");
        }
        Object cc = snap.toMap().get("crossCutting");
        if (!(cc instanceof Map<?, ?> ccm)) {
            return;
        }
        Object nodes = ccm.get("nodes");
        if (!(nodes instanceof Map<?, ?> nm)) {
            return;
        }
        Object row = nm.get(id);
        if (!(row instanceof Map<?, ?> r) || !Boolean.TRUE.equals(r.get("streamEnabled"))) {
            diffs.add("crossCutting node " + id + " should have streamEnabled=true");
        }
    }

    /**
     * edge key set.
     *
     * @param edges List<List<String>> value
     * @param streamEdges List<List<String>> value
     * @return Set<String> result
     */
    private static Set<String> edgeKeySet(List<List<String>> edges, List<List<String>> streamEdges) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (List<String> e : edges) {
            if (e != null && e.size() >= 2) {
                out.add(e.get(0) + "->" + e.get(1));
            }
        }
        for (List<String> e : streamEdges) {
            if (e != null && e.size() >= 2) {
                out.add(e.get(0) + "->" + e.get(1));
            }
        }
        return out;
    }

    /**
     * Returns whether loop body node.
     *
     * @param id String value
     * @param components List<Map<String, Object>> value
     * @return boolean result
     */
    private static boolean isLoopBodyNode(String id, List<Map<String, Object>> components) {
        for (Map<String, Object> c : components) {
            if (!IrComponentFactory.isLoop(str(c.get("type")))) {
                continue;
            }
            if (loopBodyContains(mapOf(c.get("configs")).get("loopBody"), id)) {
                return true;
            }
        }
        return false;
    }

    private static boolean loopBodyContains(Object body, String id) {
        if (!(body instanceof List<?> list)) {
            return false;
        }
        for (Object o : list) {
            if (id.equals(String.valueOf(o))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether likely loop body only.
     *
     * @param id String value
     * @param components List<Map<String, Object>> value
     * @return boolean result
     */
    private static boolean isLikelyLoopBodyOnly(String id, List<Map<String, Object>> components) {
        return isLoopBodyNode(id, components);
    }

    /**
     * map of.
     *
     * @param o Object value
     * @return Object> result
     */
    private static Map<String, Object> mapOf(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    /**
     * str.
     *
     * @param o Object value
     * @return String result
     */
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
