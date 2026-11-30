/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.state.WorkflowCommitState;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python {@code SubWorkflow._last_child_completed} / {@code reset_sub_outputs} parity: a child
 * invocation that completed normally must be followed by a clean output scope, while an
 * interrupted invocation (questioner inside the child) keeps its outputs for the resume turn.
 *
 * @since 0.1.3
 */
class LazySubWorkflowResetTest {
    @Test
    void completedChildResetsItsScopeBeforeNextRun() {
        NodeSessionApi session = newSession("composite_node_scope");
        String scope = session.executableId();
        seedScope(session, scope);

        // First invocation: no marker yet (Python _last_child_completed initial false) -> keep.
        LazySubWorkflowComponent.resetSubOutputsIfCompleted(session);
        assertThat(scopeOf(session, scope)).as("initial run keeps existing state")
                .containsKey("node_stale");

        // First invocation completed normally -> next run starts from a clean scope.
        LazySubWorkflowComponent.markChildCompleted(session, true);
        LazySubWorkflowComponent.resetSubOutputsIfCompleted(session);
        assertThat(scopeOf(session, scope)).as("completed run clears the child output scope")
                .isEmpty();
    }

    @Test
    void interruptedChildKeepsItsScopeForResume() {
        NodeSessionApi session = newSession("composite_node_scope");
        String scope = session.executableId();
        seedScope(session, scope);

        // Interrupted invocation (questioner inside the child): resume must see prior outputs.
        LazySubWorkflowComponent.markChildCompleted(session, false);
        LazySubWorkflowComponent.resetSubOutputsIfCompleted(session);
        assertThat(scopeOf(session, scope)).as("resume keeps the interrupted run's outputs")
                .containsEntry("node_stale", Map.of("userFields", Map.of("status", "4")));
    }

    private static NodeSessionApi newSession(String nodeId) {
        WorkflowSession workflow =
                new WorkflowSession("studio-test-wf", null, null, InMemoryState.create(), null);
        return new NodeSessionApi(new NodeSession(workflow, nodeId));
    }

    private static void seedScope(NodeSessionApi session, String scope) {
        Map<String, Object> childOutput = new LinkedHashMap<>();
        childOutput.put("userFields", Map.of("status", "4"));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("node_stale", childOutput);
        Object state = session.getInner().state();
        if (!(state instanceof WorkflowCommitState commitState)) {
            fail("expected WorkflowCommitState but was %s", state);
            return;
        }
        commitState.getIoState().updateById(scope, Map.of(scope, nested));
        commitState.getIoState().commit(scope);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> scopeOf(NodeSessionApi session, String scope) {
        Object state = session.getInner().state();
        if (!(state instanceof WorkflowCommitState commitState)) {
            return fail("expected WorkflowCommitState but was %s", state);
        }
        Object value = commitState.getIoState().getState().get(scope);
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        return (Map<String, Object>) map;
    }
}
