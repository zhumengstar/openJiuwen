/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.testsupport;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.WorkflowAssemblyBridge;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.util.DeepCopies;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Test-only linear workflow runner (not FEAT-031 / not production host orchestration).
 *
 * <p>Invokes nodes in list order and merges {@code userFields}. Production scheduling and edge
 * routing remain the host responsibility.
 *
 * @since 0.1.0 (2026)
 */

public final class LinearWorkflowTestSupport {
    private LinearWorkflowTestSupport() {}

    /**
     * Runtime inputs for {@link #executeLinear}.
     *
     * @param inputs inputs
     * @param session session
     * @param modelContext modelContext
     * @since 0.1.0
     */
    public record ExecInputs(Map<String, Object> inputs, NodeSessionApi session, ModelContext modelContext) {}

    /**
     * Sequential smoke path for unit tests; closes {@link WorkflowVariableScope} on exit.
     *
     * @param nodes ordered pre-built executables
     * @param scope variable scope (closed on exit)
     * @param execInputs inputs, session, and model context
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> executeLinear(
            List<? extends ComponentExecutable> nodes,
            WorkflowVariableScope scope,
            ExecInputs execInputs) {
        Map<String, Object> inputs = execInputs.inputs();
        NodeSessionApi session = execInputs.session();
        ModelContext modelContext = execInputs.modelContext();
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(scope, "scope");
        try {
            Map<String, Object> current = DeepCopies.map(inputs == null ? Map.of() : inputs);
            if (!current.containsKey("userFields")) {
                Map<String, Object> wrap = new LinkedHashMap<>();
                wrap.put("userFields", new LinkedHashMap<>(current));
                current = wrap;
            }
            for (ComponentExecutable exec : nodes) {
                Object out = exec.invoke(current, session, modelContext);
                if (out instanceof Map<?, ?> m) {
                    Map<String, Object> produced = new LinkedHashMap<>();
                    m.forEach((k, v) -> produced.put(String.valueOf(k), v));
                    current = DeepCopies.map(
                            WorkflowAssemblyBridge.mergeLinearStep(current, produced, scope));
                }
            }
            return current;
        } finally {
            scope.close();
        }
    }
}
