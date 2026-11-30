/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.flowqa.FlowQaEngine;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowConfig;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowEngine;
import com.openjiuwen.studio.dsl.flowsubworkflow.SubWorkflowException;
import com.openjiuwen.studio.dsl.flowsubworkflow.SubWorkflowExecutionStatus;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link FlowSubWorkflowEngine} Python parity helpers.
 *
 * @since 2026-08-26
 */

class FlowSubWorkflowEngineTest {
    @Test
    void packageSuccess_matchesPythonShape() {
        FlowSubWorkflowEngine engine =
                new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("n1", Map.of()));
        Map<String, Object> out = engine.packageSuccess("hi", Map.of("a", 1), Map.of("g", 2));
        assertThat(out)
                .containsEntry("responseContent", "hi")
                .containsEntry("userFields", Map.of("a", 1))
                .containsEntry("memory", Map.of("g", 2));
        assertThat(engine.nodeState().status()).isEqualTo(SubWorkflowExecutionStatus.END);
        assertThat(engine.lastChildCompleted()).isTrue();
    }

    @Test
    void parseNormalChildInvokeResult_readsStreamTail() {
        FlowSubWorkflowEngine engine =
                new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("n1", Map.of()));
        Map<String, Object> result =
                Map.of(
                        "answer",
                        "",
                        "stream",
                        List.of(Map.of("answer", "from-stream", "userFields", Map.of("x", 9))));
        FlowSubWorkflowEngine.ParsedChildResult parsed = engine.parseNormalChildInvokeResult(result);
        assertThat(parsed.responseContent()).isEqualTo("from-stream");
        assertThat(parsed.userFields()).containsEntry("x", 9);
    }

    @Test
    void findInterruptInStateTree_scansNestedCompState() {
        FlowSubWorkflowEngine engine =
                new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("nest", Map.of()));
        Map<String, Object> tree =
                Map.of(
                        "scope",
                        Map.of(
                                "child_qa",
                                Map.of(
                                        "questioner_state",
                                        Map.of("status", "user_interact", "question", "城市?"))));
        FlowSubWorkflowEngine.InterruptHit hit = engine.findInterruptInStateTree(tree).orElse(null);
        assertThat(hit).isNotNull();
        assertThat(hit.nodeId()).isEqualTo("child_qa");
        assertThat(hit.prompt()).isEqualTo("城市?");
    }

    @Test
    void statusCodes_matchPython() {
        assertThat(SubWorkflowException.CONFIG_VALIDATION_ERROR).isEqualTo(101160);
        assertThat(SubWorkflowException.WORKFLOW_INSTANCE_NOT_FOUND).isEqualTo(101161);
        assertThat(SubWorkflowException.EXECUTION_ERROR).isEqualTo(101162);
        assertThat(SubWorkflowException.STREAM_ERROR).isEqualTo(101163);
        assertThat(SubWorkflowException.EXECUTION_TIMEOUT).isEqualTo(101164);
    }

    @Test
    void packageStudioSuccess_keepsChainMarkersInsideUserFields() {
        FlowSubWorkflowEngine engine =
                new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("n1", Map.of()));
        Map<String, Object> python = engine.packageStudioSuccess(Map.of("result", "ok"), 2, null);
        assertThat(python.get("responseContent")).isEqualTo("ok");
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) python.get("userFields");
        assertThat(uf)
                .containsEntry("result", "ok")
                .containsEntry("__nestingDepth__", 2)
                .containsEntry("nestedWorkflowState", "end")
                .containsEntry("should_interrupt", false);
    }

    /**
     * M30 (issue #406) — the sub-workflow engine is the second consumer of the QA frame's
     * {@code should_interrupt}: {@code processStreamChunk} routes {@code partial_content} /
     * {@code message_end} frames into {@code handlePartialContentFrame} /
     * {@code handleMessageNodeEndFrame}, which record the prompt, and {@code stillInterrupted} then
     * reports the child as suspended (the parent hangs).
     *
     * <p>The frames fed in here are the real ones the QA engine writes for {@code needReply=false}
     * (Python hard-codes {@code "should_interrupt": True}), so this pins producer and consumer
     * together rather than restating the frame shape by hand.
     */
    @Test
    void qaFrameWithoutNeedReplyMarksChildInterrupted() {
        FlowQaEngine qa = FlowQaEngine.fromConfigs(
                "child_qa",
                Map.of("needReply", false, "qaStrategy", "index", "options", List.of("请问城市?")));
        NodeSessionApi qaSession = mock(NodeSessionApi.class);
        List<Map<String, Object>> frames = new ArrayList<>();
        doAnswer(inv -> {
                    frames.add(inv.getArgument(0));
                    return null;
                })
                .when(qaSession)
                .writeCustomStream(any());
        assertThat(qa.invoke(Map.of("userFields", Map.of()), qaSession, null).get("userFields"))
                .isEqualTo(Map.of("response", "请问城市?"));
        assertThat(frames).hasSize(2);

        FlowSubWorkflowEngine engine = new FlowSubWorkflowEngine(
                FlowSubWorkflowConfig.fromNodeConfigs("nest", Map.of("workflowId", "child-wf")));
        for (Map<String, Object> frame : frames) {
            engine.processStreamChunk(frame);
        }

        assertThat(engine.stillInterrupted(Map.of(), mock(NodeSessionApi.class))).isTrue();
        FlowSubWorkflowEngine.InterruptHit hit = engine.detectChildInterrupt(null).orElse(null);
        assertThat(hit).isNotNull();
        assertThat(hit.nodeId()).isEqualTo("child_qa");
        assertThat(hit.prompt()).isEqualTo("请问城市?");
    }
}
