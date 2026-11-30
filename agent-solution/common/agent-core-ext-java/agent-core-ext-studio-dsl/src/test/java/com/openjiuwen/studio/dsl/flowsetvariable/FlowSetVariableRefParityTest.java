/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsetvariable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M13 parity: SetVariable right-value reference resolution vs Python
 * {@code LoopSetVariableComponent.generate_value}
 * (SDK {@code openjiuwen/core/workflow/components/flow/loop/loop_comp.py}).
 *
 * <p>Python resolves a whole-string {@code ${...}} right value through
 * {@code session.get_global_state(ref)} and writes {@code None} when it misses — the raw
 * template string is never stored. Non-reference strings pass through unchanged.
 *
 * @since 2026-09-28
 */
class FlowSetVariableRefParityTest {
    private static final String TARGET = "target";

    private static WorkflowVariableScope runSetVariable(
            WorkflowVariableScope scope, Map<String, Object> variableMapping, NodeSessionApi session) {
        FlowSetVariableNode node =
                FlowSetVariableNode.fromConfigs(
                        "sv", Map.of("variableMapping", variableMapping), scope, "wf");
        node.invoke(Map.of("userFields", Map.of()), session, null);
        return scope;
    }

    private static WorkflowVariableScope runSetVariable(
            Map<String, Object> variableMapping, NodeSessionApi session) {
        return runSetVariable(new WorkflowVariableScope(), variableMapping, session);
    }

    private static NodeSessionApi statefulSession(WorkflowCommitState state, String nodeId) {
        WorkflowSession wf = new WorkflowSession("wf", null, null, state, null);
        return new NodeSessionApi(new NodeSession(wf, nodeId));
    }

    @Test
    void unresolvedRef_writesNullInsteadOfTemplateLiteral() {
        WorkflowVariableScope scope =
                runSetVariable(Map.of(TARGET, "${missing_node.field}"), mock(NodeSessionApi.class));

        assertThat(scope.snapshot()).containsKey(TARGET);
        assertThat(scope.snapshot().get(TARGET))
                .as("unresolved ${...} right value must be None/null, not the raw template")
                .isNull();
    }

    @Test
    void resolvedRefFromSessionGlobal_writesResolvedValue() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("upstream.text")).thenReturn("hello");

        WorkflowVariableScope scope = runSetVariable(Map.of(TARGET, "${upstream.text}"), session);

        assertThat(scope.snapshot().get(TARGET)).isEqualTo("hello");
    }

    @Test
    void resolvedRefFromVars_writesResolvedValue() {
        WorkflowVariableScope scope = new WorkflowVariableScope();
        scope.put("total", 3L);

        runSetVariable(scope, Map.of("totalCopy", "${total}"), mock(NodeSessionApi.class));

        assertThat(scope.snapshot().get("totalCopy")).isEqualTo(3L);
    }

    @Test
    void unresolvedRefAlongsideResolvedValue_keepsSiblingInSessionState() {
        WorkflowCommitState state = InMemoryState.create();
        NodeSessionApi session = statefulSession(state, "sv");
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("a", "${missing_node.field}");
        mapping.put("b", 5);

        WorkflowVariableScope scope = runSetVariable(mapping, session);
        state.commit();

        Map<String, Object> snapshot = scope.snapshot();
        assertThat(snapshot).containsKey("a");
        assertThat(snapshot.get("a")).isNull();
        assertThat(snapshot.get("b")).isEqualTo(5);
        assertThat(session.getState("a"))
                .as("unresolved ref reads back as null from session state (Python None)")
                .isNull();
        assertThat(session.getState("b"))
                .as("sibling variable must not be dropped by the null write")
                .isEqualTo(5);
    }

    @Test
    void memoryVariableGlobalChannel_unresolvedRefKeepsSiblingGlobal() {
        WorkflowCommitState state = InMemoryState.create();
        NodeSessionApi session = statefulSession(state, "sv");
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("${MEMORY_VARIABLE.a}", "${missing_node.field}");
        mapping.put("${MEMORY_VARIABLE.b}", 5);

        runSetVariable(mapping, session);
        state.commit();

        assertThat(session.getGlobalState("MEMORY_VARIABLE.a"))
                .as("unresolved ref reads back as null from the global channel")
                .isNull();
        assertThat(session.getGlobalState("MEMORY_VARIABLE.b"))
                .as("sibling global variable must not be dropped by the null write")
                .isEqualTo(5);
    }

    @Test
    void nonReferenceStrings_arePreservedAsIs() {
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("literal", "plain text");
        mapping.put("embedded", "prefix ${missing_node.field} suffix");

        WorkflowVariableScope scope = runSetVariable(mapping, mock(NodeSessionApi.class));

        assertThat(scope.snapshot().get("literal")).isEqualTo("plain text");
        assertThat(scope.snapshot().get("embedded")).isEqualTo("prefix ${missing_node.field} suffix");
    }

    @Test
    void whitespacePaddedRef_keepsLiteralFallback() {
        // Pinned per 2026-09-28 ruling: Python is_ref_path does not trim, so a padded
        // "  ${x}  " is not a reference there and keeps the literal fallback — it must not be
        // "tidied" into null semantics (that would create a fresh oracle divergence).
        WorkflowVariableScope scope =
                runSetVariable(Map.of(TARGET, "  ${missing_node.field}  "), mock(NodeSessionApi.class));

        assertThat(scope.snapshot().get(TARGET))
                .as("whitespace-padded ${...} is not a whole-string ref (oracle: no trim)")
                .isEqualTo("  ${missing_node.field}  ");
    }
}
