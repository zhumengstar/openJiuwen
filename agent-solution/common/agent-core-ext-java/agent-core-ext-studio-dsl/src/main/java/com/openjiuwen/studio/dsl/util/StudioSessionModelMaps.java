/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.AgentSession;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Resolve FEAT-031 Path A {@code llm_extra_configs.model_map} for Studio nodes.
 *
 * <p>Prefer Workflow/Node global state; if empty, walk parents to Agent global (hosts often write
 * via {@link com.openjiuwen.core.session.AgentSessionApi#updateState} before invoke, while Workflow
 * session may start with an empty global snapshot).
 *
 * @since 0.1.1
 */
public final class StudioSessionModelMaps {
    private StudioSessionModelMaps() {
        throw new AssertionError("no StudioSessionModelMaps instances");
    }

    /**
     * Resolve {@code model_map} for LLM / Extractor / IntentDetection consumers.
     *
     * @param session node session (nullable)
     * @return model map or empty map
     */
    public static Map<String, Object> resolveModelMap(NodeSessionApi session) {
        if (session == null) {
            return Map.of();
        }
        Map<String, Object> fromNode = extractModelMap(session.getGlobalState(
                IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY));
        if (!fromNode.isEmpty()) {
            return fromNode;
        }
        // core 0.1.17：Vertex 经 ComponentExecutable.onInvoke 包装 WorkflowRuntimeSession，
        // getInner() 泛型窄化为 NodeSession 会在运行时炸 —— 按 BaseSession 泛化走父链
        com.openjiuwen.core.session.BaseSession inner = session.getInner();
        if (inner == null) {
            return Map.of();
        }
        return resolveFromParentChain(parentOf(inner).orElse(null));
    }

    /**
     * Walk session parents for Agent global {@code llm_extra_configs.model_map}.
     *
     * @param start parent of the node session
     * @return model map or empty map
     */
    private static Map<String, Object> resolveFromParentChain(BaseSession start) {
        Optional<BaseSession> cur = Optional.ofNullable(start);
        for (int depth = 0; cur.isPresent() && depth < 8; depth++) {
            BaseSession session = cur.get();
            Optional<Map<String, Object>> hit = modelMapOnSession(session);
            if (hit.isPresent()) {
                return hit.get();
            }
            cur = parentOf(session);
        }
        return Map.of();
    }

    /**
     * Non-empty model_map on this session level, if any.
     *
     * @param cur session node
     * @return present when a non-empty map is found
     */
    private static Optional<Map<String, Object>> modelMapOnSession(BaseSession cur) {
        if (cur instanceof AgentSession agent) {
            return agentGlobalExtra(agent).flatMap(StudioSessionModelMaps::nonEmptyModelMap);
        }
        if (cur instanceof WorkflowSession workflow) {
            return workflowGlobalExtra(workflow).flatMap(StudioSessionModelMaps::nonEmptyModelMap);
        }
        return Optional.empty();
    }

    /**
     * Read Agent global {@code llm_extra_configs} when state is present.
     *
     * @param agent agent session
     * @return llm_extra_configs value when Agent state exists
     */
    private static Optional<Object> agentGlobalExtra(AgentSession agent) {
        if (agent.state() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(agent.state().getGlobal(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY));
    }

    /**
     * Read Workflow global {@code llm_extra_configs} when state is present.
     *
     * @param workflow workflow session
     * @return llm_extra_configs value when Workflow state exists
     */
    private static Optional<Object> workflowGlobalExtra(WorkflowSession workflow) {
        if (workflow.state() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(
                workflow.state().getGlobal(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY));
    }

    /**
     * Wrap a non-empty extracted {@code model_map}.
     *
     * @param raw llm_extra_configs value
     * @return optional non-empty model map
     */
    private static Optional<Map<String, Object>> nonEmptyModelMap(Object raw) {
        Map<String, Object> map = extractModelMap(raw);
        if (map.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(map);
    }

    /**
     * Resolve the parent session for Workflow or Node sessions.
     *
     * @param cur current session
     * @return parent session when available
     */
    private static Optional<BaseSession> parentOf(BaseSession cur) {
        if (cur instanceof WorkflowSession workflow) {
            return Optional.ofNullable(workflow.parent());
        }
        if (cur instanceof NodeSession node) {
            return Optional.ofNullable(node.parent());
        }
        if (cur instanceof com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession runtime) {
            return Optional.ofNullable(runtime.parent());
        }
        return Optional.empty();
    }

    /**
     * Extract nested {@code model_map} from an {@code llm_extra_configs} value.
     *
     * @param raw llm_extra_configs object
     * @return model map or empty
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractModelMap(Object raw) {
        if (!(raw instanceof Map<?, ?> extra)) {
            return Map.of();
        }
        Object map = extra.get(IrModelMapping.SESSION_MODEL_MAP_KEY);
        if (!(map instanceof Map<?, ?> mm)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        mm.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
