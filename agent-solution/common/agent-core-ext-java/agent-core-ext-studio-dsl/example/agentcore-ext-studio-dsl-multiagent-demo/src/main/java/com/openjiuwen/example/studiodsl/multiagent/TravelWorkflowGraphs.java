/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.workflow.GraphWorkflowAssembler;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Local workflow graphs of the travel assistant (host-injected into the controller's
 * {@code WorkflowGraphControllerWorkflowExecutor}). Three hand-written core {@link Workflow}
 * graphs, dispatched by {@code WorkflowContext.getWorkflowId()}:
 *
 * <ul>
 *   <li>{@link #WF_ASSIST} — 通用出行咨询: start → LLM/message → end;</li>
 *   <li>{@link #WF_HOTEL} — 酒店预订: start → questioner (追问入住日期/晚数, 挂起触发 controller
 *       interrupt) → LLM/message → end; 中断恢复时执行器把用户回复 seed 进交互输入,
 *       QuestionerEngine 经 userLatestInput 取回;</li>
 *   <li>{@link #WF_DEFAULT} — 意图不明/防环兜底.</li>
 * </ul>
 *
 * <p>Every graph has a real-LLM variant ({@code FlowLlmNode}, key from env) and a degraded
 * variant ({@code FlowMessageNode} with the same {@code {{query}}} / {@code {{USER_RESPONSE}}}
 * placeholders) — choose with {@code useLlm} so the demo runs offline and e2e-safe without a
 * key. The {@code FlowLlmNode} output id is {@code answer}; {@code FlowEndNode} renders
 * {@code {{answer}}} as the final message the controller executor reports.</p>
 *
 * @since 0.1.2
 */
public final class TravelWorkflowGraphs {
    /** config name / workflow id of the general-assist workflow (分类3). */
    public static final String WF_ASSIST = "wf-assist";

    /** config name / workflow id of the hotel-booking workflow (分类4). */
    public static final String WF_HOTEL = "wf-hotel-booking";

    /** config name / workflow id of the default fallback workflow (分类1). */
    public static final String WF_DEFAULT = "wf-default";

    private TravelWorkflowGraphs() {
    }

    /**
     * Assemble the workflow graph for a workflow context (never null — unknown ids get an
     * empty start→end graph whose empty answer the executor surfaces as an empty message_end).
     *
     * @param context workflow context of the current run
     * @param useLlm  true → {@code FlowLlmNode} graphs, false → degraded message graphs
     * @return the executable graph
     * @since 0.1.2
     */
    public static Workflow assemble(WorkflowContext context, boolean useLlm) {
        String workflowId = context == null ? null : context.getWorkflowId();
        return switch (workflowId == null ? "" : workflowId) {
            case WF_ASSIST -> assistGraph(useLlm);
            case WF_HOTEL -> hotelGraph(useLlm);
            case WF_DEFAULT -> defaultGraph(useLlm);
            default -> emptyGraph();
        };
    }

    /**
     * Assembler adapter for {@code WorkflowGraphControllerWorkflowExecutor} — the controller
     * slice's host-injected graph assembly hook.
     *
     * @param useLlm true → {@code FlowLlmNode} (real LLM), false → {@code FlowMessageNode} (degraded)
     * @return the graph assembler
     * @since 0.1.2
     */
    public static GraphWorkflowAssembler assembler(boolean useLlm) {
        return context -> assemble(context, useLlm);
    }

    /**
     * Core 0.1.16 start-schema convention (IR parity, see
     * {@code IrStartInputsSchemaParityTest}): {@code "${query}"}-style refs are resolved
     * against the <em>top-level</em> keys of the committed stream inputs; downstream nodes
     * reference upstream outputs by component id ({@code "${start.systemFields.query}"},
     * {@code "${msg1.result}"}). Without this schema the start node receives {@code {}}
     * and all inputs are lost (Task 4 实测，Ruling 5)。
     *
     * @return the start-node input schema (top-level query/sys/global_variables refs)
     */
    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    private static Workflow assistGraph(boolean useLlm) {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        if (useLlm) {
            wf.addWorkflowComp("llm1", FlowLlmNode.fromConfigs("llm1", LlmSupport.llmNodeConfigs("llm1",
                    "你是差旅助手，回答通用出行咨询（航班/酒店/退改签建议），保持简洁，数据为模拟。",
                    "用户问题：{{query}}")),
                    Map.of("userFields", Map.of("query", "${start.systemFields.query}")), null);
            wf.addConnection("start", "llm1");
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{answer}}")),
                    Map.of("userFields", Map.of("answer", "${llm1.answer}")), null);
            wf.addConnection("llm1", "end");
        } else {
            wf.addWorkflowComp("msg1", FlowMessageNode.fromConfigs("msg1", Map.of("template",
                    LlmSupport.DEGRADED_MARKER + " 我是差旅助手，可帮您查询航班、预订酒店、办理退改签。您的问题：{{query}}")),
                    Map.of("userFields", Map.of("query", "${start.systemFields.query}")), null);
            wf.addConnection("start", "msg1");
            // 降级图消息节点输出键是 result（FlowMessageEngine），end 模板用 {{result}}
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "${msg1.result}")), null);
            wf.addConnection("msg1", "end");
        }
        return wf;
    }

    private static Workflow hotelGraph(boolean useLlm) {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("ask", FlowQuestionerNode.fromConfigs("ask", Map.of(
                "questionContent", "请问您计划哪天入住，住几晚？",
                "extractFieldsFromResponse", false)), Map.of(), null);
        wf.addConnection("start", "ask");
        if (useLlm) {
            wf.addWorkflowComp("llm1", FlowLlmNode.fromConfigs("llm1", LlmSupport.llmNodeConfigs("llm1",
                    "你是酒店预订助手，根据用户补充信息生成预订确认话术（模拟数据）。",
                    // 恢复时 query 是原任务（第一轮）的输入，只有 USER_RESPONSE 是恢复注入的新输入
                    "用户补充信息：{{USER_RESPONSE}}")),
                    // ask→llm1 的 USER_RESPONSE 引用形状以 Task 5 resume 实测为准（Ruling 5）
                    Map.of("userFields", Map.of("USER_RESPONSE", "${ask.userFields.USER_RESPONSE}")), null);
            wf.addConnection("ask", "llm1");
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{answer}}")),
                    Map.of("userFields", Map.of("answer", "${llm1.answer}")), null);
            wf.addConnection("llm1", "end");
        } else {
            wf.addWorkflowComp("msg1", FlowMessageNode.fromConfigs("msg1", Map.of("template",
                    // 同上：恢复注入的 USER_RESPONSE 才是第二轮输入（query 是原任务的旧值）
                    LlmSupport.DEGRADED_MARKER + " 已受理您的酒店预订（模拟数据），入住信息：{{USER_RESPONSE}}")),
                    // ask→msg1 的 USER_RESPONSE 引用形状以 Task 5 resume 实测为准（Ruling 5）
                    Map.of("userFields", Map.of("USER_RESPONSE", "${ask.userFields.USER_RESPONSE}")), null);
            wf.addConnection("ask", "msg1");
            // 降级图的消息节点输出键是 result（FlowMessageEngine），end 模板必须引用
            // {{result}}——若用 {{answer}}，渲染时 userFields 无 answer 键 → 空串
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "${msg1.result}")), null);
            wf.addConnection("msg1", "end");
        }
        return wf;
    }

    private static Workflow defaultGraph(boolean useLlm) {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        if (useLlm) {
            wf.addWorkflowComp("llm1", FlowLlmNode.fromConfigs("llm1", LlmSupport.llmNodeConfigs("llm1",
                    "你是差旅助手，用户意图不明时请礼貌引导，简要说明可提供的服务。",
                    "用户输入：{{query}}")),
                    Map.of("userFields", Map.of("query", "${start.systemFields.query}")), null);
            wf.addConnection("start", "llm1");
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{answer}}")),
                    Map.of("userFields", Map.of("answer", "${llm1.answer}")), null);
            wf.addConnection("llm1", "end");
        } else {
            wf.addWorkflowComp("msg1", FlowMessageNode.fromConfigs("msg1", Map.of("template",
                    LlmSupport.DEGRADED_MARKER + " 未能识别您的意图，请尝试：查询航班、预订酒店、退改签。您输入了：{{query}}")),
                    Map.of("userFields", Map.of("query", "${start.systemFields.query}")), null);
            wf.addConnection("start", "msg1");
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "${msg1.result}")), null);
            wf.addConnection("msg1", "end");
        }
        return wf;
    }

    private static Workflow emptyGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{answer}}")),
                Map.of("userFields", Map.of("answer", "${answer}")), null);
        wf.addConnection("start", "end");
        return wf;
    }
}
