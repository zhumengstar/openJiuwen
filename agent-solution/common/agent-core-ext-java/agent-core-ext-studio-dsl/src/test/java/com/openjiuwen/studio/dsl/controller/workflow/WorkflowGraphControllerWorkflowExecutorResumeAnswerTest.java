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
 * 独立测试类（与 {@link WorkflowGraphControllerWorkflowExecutorTest} 同包不同类）：锁 resume
 * 轮的答案内容 —— end 渲染 questioner 回复派生内容（{@code ${ask.userFields.USER_RESPONSE}}，
 * seed 经 {@code InteractiveInput.rawInputs} 一次性送达 questioner，2026-09-22 实证）。
 *
 * <p><b>为什么独立成类（测试环境注记，2026-09-22 实测）</b>：同一内容断言放在
 * {@code WorkflowGraphControllerWorkflowExecutorTest} 类内时，会被同 JVM 内其它已完成
 * 图运行的用例干扰（resume 轮 questioner 的 USER_RESPONSE 偶发为空）—— 共享的
 * core-global 内存 checkpointer 单例（会话注册表/驱逐）的序相关行为，属核心环境问题
 * （core 0.1.16 只读，不可从 SDK 侧修复），非本变更引入的产品缺陷。本类独立运行稳定。
 * 同 JVM 跨类共跑也稳定（隔离类在 executor 类之后运行实测通过）。</p>
 *
 * <p>不锁 "{@code $}{@code {query}}"-style 提交输入：core 0.1.16 的
 * {@code commitUserInputs} 对任何 InteractiveInput 短路、resume 轮 ioState 恒为空
 * （见执行器 resume 契约 javadoc 的探针记录），query 派生内容在 resume 轮解析为空是
 * 核心约束，不是执行器缺陷。core 0.1.17 起执行器为同一会话沿用稳定 workflow session id，
 * 由 checkpointer 恢复挂起点的图/loop/节点状态（0.1.16 的 run-unique 隔离已移除；
 * loop 簿记恢复由 0.1.17 修复，见执行器 javadoc）。</p>
 */
class WorkflowGraphControllerWorkflowExecutorResumeAnswerTest {
    private static WorkflowContext context(String workflowId) {
        return new WorkflowContext(workflowId, workflowId, "desc", WorkflowStatus.RUNNING,
                null, null, Map.of(), ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, workflowId, null, null);
    }

    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    private static Workflow questionerAnswerGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("ask", FlowQuestionerNode.fromConfigs("ask", Map.of(
                "questionContent", "请问您计划哪天入住，住几晚？",
                "extractFieldsFromResponse", false)), Map.of(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                Map.of("userFields", Map.of("result", "${ask.userFields.USER_RESPONSE}")), null);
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

    @Test
    void resumeRoundAnswerRendersSeededReplyNonEmpty() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> questionerAnswerGraph(),
                new com.openjiuwen.core.session.AgentSession("iso-resume-answer", null, null));
        WorkflowRun run = executor.createRun(context("wf-iso-answer"), "iso-resume-answer");
        List<Object> first = drain(run.astream(Map.of("query", "帮我订酒店")));
        assertThat(mapFrame(first.get(first.size() - 1)).get("type")).isEqualTo("controller_interrupt");
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted");
        Object checkpoint = run.getWorkflowState();
        assertThat(checkpoint).isNotNull();

        WorkflowRun resumed = executor.resumeRun(context("wf-iso-answer"), "iso-resume-answer", checkpoint);
        List<Object> second = drain(resumed.astream(Map.of(
                "query", "下周三入住，住两晚",
                "inputs", Map.of("raw_inputs", "下周三入住，住两晚"))));

        assertThat(second).hasSize(2);
        assertThat(mapFrame(second.get(0)).get("type")).isEqualTo("message_end");
        assertThat(String.valueOf(frameData(second.get(0)).get("answer"))).contains("下周三入住，住两晚");
        assertThat(resumed.getExecuteStatus()).isEqualTo("finished");
        assertThat(resumed.getWorkflowState()).isNull();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapFrame(Object item) {
        return (Map<String, Object>) item;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frameData(Object item) {
        return (Map<String, Object>) mapFrame(item).get("data");
    }
}
