/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Nesting depth guard tests for Studio DSL (FEAT-031).
 *
 * @since 2026-08-17
 */
class NestingDepthTest {
    @Test
    void nestingBeyondMax_rejectedAtCreate() {
        NodeBuildContext parent = new NodeBuildContext("wf", 5, 5, null, configs -> null);
        assertThatThrownBy(
                        () ->
                                AssemblyTestSupport.subWorkflowNode(
                                        "nest",
                                        Map.of("workflowId", "x"),
                                        List.of(
                                                new StudioSubWorkflowAssembler.OrderedChild(
                                                        "s", FlowStartNode.fromConfigs("s", Map.of()))),
                                        parent))
                .isInstanceOf(NodeExecutionException.class)
                .satisfies(
                        ex -> {
                            if (!(ex instanceof NodeExecutionException ne)) {
                                throw new AssertionError("expected NodeExecutionException");
                            }
                            assert ne.causeCode() == NodeCauseCode.NESTING_DEPTH_EXCEEDED;
                            assert "nest".equals(ne.nodeId());
                        });
    }

    @Test
    void childRunnerRejectsAlreadyOverMaxDepth() {
        NodeBuildContext over = new NodeBuildContext("wf", 6, 5, null, configs -> null);
        assertThatThrownBy(
                        () ->
                                NodeBuildContext.requireChildWithinLimit(
                                        over, "intent-child", "jiuwen.subWorkflow"))
                .isInstanceOf(NodeExecutionException.class)
                .satisfies(
                        ex -> {
                            if (!(ex instanceof NodeExecutionException ne)) {
                                throw new AssertionError("expected NodeExecutionException");
                            }
                            assert ne.causeCode() == NodeCauseCode.NESTING_DEPTH_EXCEEDED;
                        });
    }

    /**
     * Problem 15: over-depth childCtx is allowed at construct; invoke must surface
     * {@code NESTING_DEPTH_EXCEEDED} (maxNestingDepth=1, depth=2).
     */
    @Test
    void invoke_rejectsSecondNestWhenMaxIsOne_bypassingAssemblerGuard() {
        NodeBuildContext over = new NodeBuildContext("wf", 2, 1, null, configs -> null);
        var children =
                List.of(
                        new StudioSubWorkflowAssembler.OrderedChild(
                                "s", FlowStartNode.fromConfigs("s", Map.of())));
        var assembled = AssemblyTestSupport.assembleChild("inner-wf", children, "inner", over);
        var node =
                AssemblyTestSupport.subWorkflowNode(
                        "inner", Map.of("workflowId", "inner-wf"), assembled, over);
        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of("userFields", Map.of()),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .satisfies(
                        ex -> {
                            if (!(ex instanceof NodeExecutionException ne)) {
                                throw new AssertionError("expected NodeExecutionException");
                            }
                            assert ne.causeCode() == NodeCauseCode.NESTING_DEPTH_EXCEEDED;
                            assert "inner".equals(ne.nodeId());
                        });
    }
}
