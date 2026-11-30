/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 独立测试类（与 {@link WorkflowGraphControllerWorkflowExecutorResumeAnswerTest} 同包不同类）：
 * 锁 resume 轮的 <em>state 提交</em>契约 —— #440 E17（Loop 的 {@code arrLoopVar} 引用在恢复轮
 * 解析为 String 而非提取列表）的根因回归。
 *
 * <p>core 0.1.17 的 {@code CompiledGraph.commitUserInputs} 对非 {@code InteractiveInput} 输入
 * 提交 global state，{@code Workflow.CheckpointerGraphAdapter} 对
 * {@code {inputs: InteractiveInput, ...}} 形态提取恢复输入 —— 恢复轮须保留控制器输入的其余键
 * （{@code query}/{@code workflow_req_params}）并仅把 {@code inputs} 键替换为
 * {@link com.openjiuwen.core.session.interaction.InteractiveInput}（oracle
 * {@code workflow_handler.py} 恢复轮同款形态）。裸 {@code InteractiveInput} 会短路提交，
 * 恢复轮 {@code ${query}} / {@code ${workflow_req_params...}} 引用解析为空 ——
 * 0.1.16 时代该 hybrid 探针曾被实证否定（见执行器 resume 契约 javadoc），0.1.17 下已解除。</p>
 */
class WorkflowGraphControllerWorkflowExecutorResumeStateTest {
    private static WorkflowContext context(String workflowId) {
        return new WorkflowContext(workflowId, workflowId, "desc", WorkflowStatus.RUNNING,
                null, null, Map.of(), ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, workflowId, null, null);
    }

    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    private static Workflow resumeStateGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("ask", FlowQuestionerNode.fromConfigs("ask", Map.of(
                "questionContent", "请问您计划哪天入住，住几晚？",
                "extractFieldsFromResponse", false)), Map.of(), null);
        Map<String, Object> endFields = new LinkedHashMap<>();
        endFields.put("result", "${ask.userFields.USER_RESPONSE}");
        endFields.put("queryEcho", "${query}");
        endFields.put("wrpEcho", "${workflow_req_params.global_variables.questions}");
        endFields.put("wrpEcho2", "${workflow_req_params.global_variables}");
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                Map.of("userFields", endFields), null);
        wf.addConnection("start", "ask");
        wf.addConnection("ask", "end");
        return wf;
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> out = new ArrayList<>();
        while (frames.hasNext()) {
            out.add(frames.next());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frameData(Object item) {
        return (Map<String, Object>) ((Map<String, Object>) item).get("data");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> endUserFields(List<Object> frames) {
        for (Object f : frames) {
            if ("workflow_end".equals(String.valueOf(((Map<?, ?>) f).get("type")))) {
                return (Map<String, Object>) frameData(f).get("user_fields");
            }
        }
        return Map.of();
    }

    /**
     * 恢复轮保留控制器输入的其余键：{@code ${query}} 解析到第二轮提交值、
     * {@code ${workflow_req_params.global_variables.questions}} 解析到提取列表（类型保真，
     * 非 String）—— #440 E17 的 Loop {@code arrLoopVar} 引用形态。
     */
    @Test
    void resumeRoundCommitsWorkflowReqParamsForDownstreamRefs() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> resumeStateGraph(),
                new com.openjiuwen.core.session.AgentSession("iso-resume-state", null, null));
        WorkflowRun run = executor.createRun(context("wf-resume-state"), "iso-resume-state");
        List<Object> first = drain(run.astream(Map.of(
                "query", "帮我订酒店",
                "workflow_req_params", Map.of("global_variables", Map.of("questions", List.of("R1"))))));
        assertThat(first.get(first.size() - 1)).isInstanceOf(Map.class);
        assertThat(String.valueOf(((Map<?, ?>) first.get(first.size() - 1)).get("type")))
                .isEqualTo("controller_interrupt");
        Object checkpoint = run.getWorkflowState();
        assertThat(checkpoint).isNotNull();

        WorkflowRun resumed = executor.resumeRun(context("wf-resume-state"), "iso-resume-state", checkpoint);
        List<Object> second = drain(resumed.astream(Map.of(
                "query", "下周三入住，住两晚",
                "workflow_req_params", Map.of("global_variables", Map.of("questions", List.of("A", "B"))),
                "inputs", Map.of("raw_inputs", "下周三入住，住两晚"))));

        Map<String, Object> uf = endUserFields(second);
        // 恢复轮 query 提交可见（0.1.16 裸 InteractiveInput 下为 null）
        assertThat(uf).containsEntry("queryEcho", "下周三入住，住两晚");
        // 提取结果（list）在恢复轮可解析且类型保真 —— E17 Loop arrLoopVar 引用形态
        assertThat(uf.get("wrpEcho")).isEqualTo(List.of("A", "B"));
        assertThat(uf.get("wrpEcho2")).isEqualTo(Map.of("questions", List.of("A", "B")));
        // 恢复答案渲染不受影响（既有 ResumeAnswerTest 契约）
        assertThat(String.valueOf(uf.get("result"))).contains("下周三入住，住两晚");
        assertThat(resumed.getExecuteStatus()).isEqualTo("finished");
    }

    private static Map<String, Object> e17StartSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("questions", "${questions}");
        return schema;
    }

    private static Workflow e17ShapeGraph() {
        Workflow wf = new Workflow();
        Map<String, Object> startConfigs = new LinkedHashMap<>();
        startConfigs.put("userFields", Map.of("inputs", List.of(
                Map.of("id", "questions", "type", "array", "required", true))));
        wf.setStartComp("node_start",
                FlowStartNode.fromConfigs("node_start", startConfigs), e17StartSchema(), null);
        wf.setEndComp("node_end",
                FlowEndNode.fromConfigs("node_end", Map.of("responseTemplate", "{{result}}")),
                Map.of("userFields", Map.of("result", "${node_start.userFields.questions}")), null);
        wf.addConnection("node_start", "node_end");
        return wf;
    }

    /**
     * #440 E17 fresh-run 回归：oracle {@code WorkflowWrapper._build_global_state_params} 对齐 ——
     * {@code workflow_req_params.global_variables} 展开为顶层 {@code _request}（过滤系统键）/
     * {@code global_variables} 并经 {@code commitUserInputs} 写入 global state；Start 的声明字段
     * （{@code questions}，array）从 {@code _request} 补齐（oracle {@code start.py
     * _assemble_output} parity）。修复前 Start 输出无 questions → 下游
     * {@code ${node_start.userFields.questions}} 解析失败（字面量回退 String）→ Loop 报
     * {@code Expected list for 'arrLoopVar.item' in loop_array, got String}。
     */
    @Test
    void freshRunExpandsGlobalVariablesIntoRequestForStartBackfill() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> e17ShapeGraph(),
                new com.openjiuwen.core.session.AgentSession("iso-e17-shape", null, null));
        WorkflowRun run = executor.createRun(context("wf-e17-shape"), "iso-e17-shape");
        List<Object> frames = drain(run.astream(Map.of(
                "query", "E17-LOOP-ITEM-1,E17-LOOP-ITEM-2",
                "workflow_req_params", Map.of("global_variables",
                        Map.of("questions", List.of("E17-LOOP-ITEM-1", "E17-LOOP-ITEM-2"))))));

        Map<String, Object> uf = endUserFields(frames);
        // Start 的 questions 从 _request 补齐：原生列表（类型保真，非字面量 String）
        assertThat(uf.get("result")).isEqualTo(List.of("E17-LOOP-ITEM-1", "E17-LOOP-ITEM-2"));
        assertThat(run.getExecuteStatus()).isEqualTo("finished");
    }
}
