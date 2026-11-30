/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 真实 Studio 导出形态的 array loop：节点级 {@code outputs} 是 {@code {userFields: {result: ${body…}}}}
 * 信封，循环聚合结果必须落在 {@code node_loop.userFields.result}（下游 {@code ${node_loop.userFields.result}}
 * 可直接引用），不得嵌套成 {@code userFields.userFields.result}。
 *
 * @since 0.1.3
 */
class LoopDeclaredEnvelopeOutputsTest {
    private static final String WORKFLOW_ID = "loop-envelope-out";

    @Test
    void declaredEnvelopeOutputsSurfaceAsUserFieldsResult() {
        Workflow workflow = StudioIrSdk.loadWorkflow(
                loopWorkflowIr(),
                IrAssembleContext.builder().workflowId(WORKFLOW_ID).build());

        WorkflowOutput out = workflow.invoke(
                Map.of("query", "run", "questions", List.of("ITEM-A", "ITEM-B")),
                new WorkflowSession("loop-envelope-out-session", null, null, InMemoryState.create(), null),
                null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(String.valueOf(out.getResult()))
                .as("End 模板消费 ${node_loop.userFields.result}——循环聚合结果必须可解析")
                .contains("ITEM-A", "ITEM-B");
    }

    private static Map<String, Object> loopWorkflowIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", WORKFLOW_ID);
        ir.put("workflowName", WORKFLOW_ID);
        ir.put("components", List.of(startNode(), loopNode(), messageNode(), endNode()));
        ir.put("connections", List.of(
                edge("node_start", "node_loop"), edge("node_loop", "node_end")));
        return ir;
    }

    /**
     * start 声明 array 入参 questions（调用方 metadata.inputs 提供）。
     *
     * @return start 节点 Map
     */
    private static Map<String, Object> startNode() {
        Map<String, Object> query = Map.of("sourceType", "input", "id", "query", "type", "string");
        Map<String, Object> questions = Map.of(
                "sourceType", "null", "id", "questions", "type", "array", "required", true);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of(
                "systemFields", Map.of("inputs", List.of(query), "outputs", List.of(query)),
                "userFields", Map.of("inputs", List.of(questions), "outputs", List.of(questions))));
        n.put("inputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of()));
        n.put("outputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of("questions", "")));
        return n;
    }

    /**
     * array loop：数组取 start 的 questions，产出 result（信封形式节点级 outputs）。
     *
     * @return loop 节点 Map
     */
    private static Map<String, Object> loopNode() {
        Map<String, Object> arrLoopVar = Map.of(
                "sourceType", "ref", "id", "arrLoopVar", "type", "array", "required", true,
                "value", "${node_start.userFields.questions}");
        Map<String, Object> result = Map.of(
                "sourceType", "ref", "id", "result", "type", "array", "required", false,
                "value", "${node_msg.userFields.result}");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_loop");
        n.put("type", "jiuwen.loop");
        n.put("configs", Map.of(
                "loopType", "array",
                "loopBody", List.of("node_msg"),
                "preDefinedFields", Map.of("inputs", List.of(arrLoopVar), "outputs", List.of()),
                "userFields", Map.of("inputs", List.of(), "outputs", List.of(result))));
        n.put("inputs", Map.of("userFields", Map.of(), "arrLoopVar", "${node_start.userFields.questions}"));
        n.put("outputs", Map.of("userFields", Map.of(
                "result", "${node_msg.userFields.result}")));
        return n;
    }

    /**
     * loop 体：message 回显当前元素（raw 值）。
     *
     * @return message 节点 Map
     */
    private static Map<String, Object> messageNode() {
        Map<String, Object> item = Map.of(
                "sourceType", "ref", "id", "value", "type", "string",
                "value", "${node_loop.arrLoopVar.item}");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_msg");
        n.put("type", "jiuwen.message");
        n.put("configs", Map.of(
                "template", "{{value}}",
                "userFields", Map.of("inputs", List.of(item), "outputs", List.of()),
                "systemFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("value", "${node_loop.arrLoopVar.item}")));
        n.put("outputs", Map.of("userFields", Map.of(
                "result", "${node_msg.userFields.result}")));
        return n;
    }

    /**
     * End：模板直接消费循环聚合结果。
     *
     * @return end 节点 Map
     */
    private static Map<String, Object> endNode() {
        Map<String, Object> loopResult = Map.of(
                "sourceType", "ref", "id", "loop_result", "type", "array",
                "value", "${node_loop.userFields}");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put("configs", Map.of(
                "responseMode", "directResponse",
                "responseTemplate", "{{loop_result}}",
                "isStreamOut", false,
                "userFields", Map.of("inputs", List.of(loopResult), "outputs", List.of()),
                "systemFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("loop_result", "${node_loop.userFields}")));
        n.put("outputs", Map.of("userFields", Map.of(
                "result", "${node_msg.userFields.result}")));
        return n;
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to));
    }
}
