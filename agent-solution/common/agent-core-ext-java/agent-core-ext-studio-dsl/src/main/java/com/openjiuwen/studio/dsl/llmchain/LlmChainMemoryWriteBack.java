/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableEngine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Writes JSON LLM structured fields into {@code MEMORY_VARIABLE.*} global state and mirrors them
 * onto {@code node_start.memory.*} io outputs so Studio ParamExtraction expanded graphs (Branch /
 * End refs to {@code node_start.memory.*}, rewritten to {@code MEMORY_VARIABLE.*} at assemble) can
 * observe extraction results.
 *
 * <p>Aligns with FEAT-031 extractor semantics on the real Studio export shape (LLM + branch +
 * ParamOutput), without requiring the L2 {@code jiuwen.extractor} component.
 *
 * @since 0.1.2
 */
public final class LlmChainMemoryWriteBack {
    private static final String START_NODE_ID = "node_start";
    private static final String MEMORY = "memory";
    private static final String USER_FIELDS = "userFields";

    private LlmChainMemoryWriteBack() {
        throw new AssertionError("no LlmChainMemoryWriteBack instances");
    }

    /**
     * Persist parsed / formatted JSON fields to global memory and start-node io. No-op for
     * non-json responses or null session.
     *
     * @param session node session
     * @param responseType LLM response format type
     * @param rawContent raw model text
     * @param formatted formatResponse userFields (may be null)
     */
    public static void writeJsonFields(
            NodeSessionApi session,
            String responseType,
            String rawContent,
            Map<String, Object> formatted) {
        if (session == null || !"json".equals(responseType)) {
            return;
        }
        Map<String, Object> fields = collectFields(rawContent, formatted);
        if (fields.isEmpty()) {
            return;
        }
        writeGlobal(session, fields);
        mirrorToStartNodeMemory(session, fields);
    }

    private static Map<String, Object> collectFields(String rawContent, Map<String, Object> formatted) {
        Map<String, Object> fields = new LinkedHashMap<>();
        Map<String, Object> parsed =
                LlmChainPrompt.strictExtractJson(rawContent == null ? "" : rawContent);
        if (!parsed.isEmpty()) {
            parsed.forEach((k, v) -> putField(fields, k, v));
        }
        if (formatted != null) {
            formatted.forEach((k, v) -> {
                if (skipFormattedKey(k)) {
                    return;
                }
                putField(fields, k, v);
            });
        }
        return fields;
    }

    private static void writeGlobal(NodeSessionApi session, Map<String, Object> fields) {
        Map<String, Object> patch = new LinkedHashMap<>();
        fields.forEach((k, v) -> patch.put(FlowSetVariableEngine.MEMORY_PREFIX + k, v));
        try {
            session.updateGlobalState(Map.copyOf(patch));
        } catch (IllegalStateException | ClassCastException | NullPointerException
                | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft — mock sessions / closed graphs
        }
    }

    /**
     * Merge extraction fields into {@code node_start} io outputs under {@code memory} and
     * {@code userFields.memory}, then commitCmp so End/Branch {@code ${node_start.memory.*}}
     * (pre-rewrite) and any unre-written refs resolve without waiting for a full graph commit.
     *
     * @param session node session
     * @param fields extracted field map
     */
    static void mirrorToStartNodeMemory(NodeSessionApi session, Map<String, Object> fields) {
        try {
            BaseSession inner = session.getInner();
            String parentId;
            if (inner instanceof NodeSession nodeSession) {
                parentId = nodeSession.parentId();
            } else if (inner instanceof com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession runtime) {
                parentId = runtime.parentId();
            } else {
                return;
            }
            if (!(inner.state() instanceof WorkflowCommitState current)) {
                return;
            }
            Object existing = current.getOutputs(START_NODE_ID);
            Map<String, Object> startOut = mutableMap(existing);
            Map<String, Object> memory = nestedMutable(startOut, MEMORY);
            memory.putAll(fields);
            Map<String, Object> uf = nestedMutable(startOut, USER_FIELDS);
            Map<String, Object> ufMemory = nestedMutable(uf, MEMORY);
            ufMemory.putAll(fields);

            WorkflowCommitState startNs =
                    current.createNodeState(START_NODE_ID, parentId);
            startNs.setOutputs(startOut);
            startNs.commitCmp();
        } catch (IllegalStateException | ClassCastException | NullPointerException
                | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft
        }
    }

    private static void putField(Map<String, Object> fields, String key, Object value) {
        if (key == null || key.isBlank()) {
            return;
        }
        fields.put(key, value);
    }

    private static boolean skipFormattedKey(String key) {
        return "reasoning_content".equals(key) || "raw_output".equals(key) || "final_output".equals(key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mutableMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nestedMutable(Map<String, Object> parent, String key) {
        Object cur = parent.get(key);
        if (cur instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) m);
            parent.put(key, copy);
            return copy;
        }
        Map<String, Object> neu = new LinkedHashMap<>();
        parent.put(key, neu);
        return neu;
    }
}
