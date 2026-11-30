/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.graph.Executable;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.workflow.ComponentComposable;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 图执行器对话历史注入（多轮恢复）：请求信封里的 {@code conversation_history} 必须升格为
 * core {@link ModelContext} 传给 {@code Workflow.stream}，否则 LLM 节点
 * {@code LlmChainPrompt#getChatHistory} 恒空（Java A2A 多轮 prompt 缺失历史、离线 mock 回放
 * 全部指纹未命中）。
 *
 * @since 0.1.3
 */
class WorkflowGraphControllerWorkflowExecutorHistoryTest {
    private static WorkflowContext context(String workflowId) {
        return new WorkflowContext(workflowId, workflowId, "desc", WorkflowStatus.RUNNING,
                null, null, Map.of(), ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, workflowId, null, null);
    }

    private static Map<String, Object> startSchema() {
        return Map.of(
                "query", "${query}",
                "sys", "${sys}",
                "global_variables", "${global_variables}");
    }

    private static List<String> roles(List<BaseMessage> messages) {
        return messages.stream().map(BaseMessage::getRole).toList();
    }

    private static List<String> contents(List<BaseMessage> messages) {
        return messages.stream().map(BaseMessage::getContentAsString).toList();
    }

    @Test
    void historyMessagesReadsDirectListAndFiltersUnknownOrEmptyEntries() {
        Map<String, Object> input = Map.of(
                "conversation_history",
                List.of(
                        Map.of("role", "user", "content", "上一轮提问"),
                        Map.of("role", "assistant", "content", "上一轮回答"),
                        Map.of("role", "system", "content", "系统提示"),
                        Map.of("role", "tool", "content", "工具结果"),
                        Map.of("role", "user", "content", "")));

        List<BaseMessage> messages = WorkflowGraphControllerWorkflowExecutor.historyMessages(input);

        assertThat(roles(messages)).containsExactly("user", "assistant", "system");
        assertThat(contents(messages)).containsExactly("上一轮提问", "上一轮回答", "系统提示");
    }

    @Test
    void historyMessagesFallsBackToWorkflowReqParams() {
        Map<String, Object> input = Map.of(
                "workflow_req_params",
                Map.of("conversation_history", List.of(
                        Map.of("role", "user", "content", "参数历史"))));

        List<BaseMessage> messages = WorkflowGraphControllerWorkflowExecutor.historyMessages(input);

        assertThat(contents(messages)).containsExactly("参数历史");
    }

    @Test
    void historyMessagesPrefersDirectListOverWorkflowReqParams() {
        Map<String, Object> input = Map.of(
                "conversation_history", List.of(Map.of("role", "user", "content", "顶层")),
                "workflow_req_params",
                Map.of("conversation_history", List.of(Map.of("role", "user", "content", "参数"))));

        List<BaseMessage> messages = WorkflowGraphControllerWorkflowExecutor.historyMessages(input);

        assertThat(contents(messages)).containsExactly("顶层");
    }

    @Test
    void historyMessagesSerializesStructuredContentLikePythonJsonDumps() {
        Map<String, Object> input = Map.of(
                "conversation_history",
                List.of(Map.of("role", "user", "content", Map.of("query", "转账"))));

        List<BaseMessage> messages = WorkflowGraphControllerWorkflowExecutor.historyMessages(input);

        assertThat(contents(messages)).hasSize(1);
        assertThat(contents(messages).get(0)).contains("\"query\"").contains("转账").startsWith("{");
    }

    @Test
    void historyMessagesReturnsEmptyForMissingOrMalformedHistory() {
        assertThat(WorkflowGraphControllerWorkflowExecutor.historyMessages(null)).isEmpty();
        assertThat(WorkflowGraphControllerWorkflowExecutor.historyMessages(Map.of())).isEmpty();
        assertThat(WorkflowGraphControllerWorkflowExecutor.historyMessages(
                Map.of("conversation_history", "not-a-list"))).isEmpty();
        assertThat(WorkflowGraphControllerWorkflowExecutor.historyMessages(
                Map.of("conversation_history", List.of("scalar-entry")))).isEmpty();
    }

    @Test
    void graphNodesReceiveRequestHistoryThroughModelContext() {
        AtomicReference<ModelContext> captured = new AtomicReference<>();
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> capturingGraph(captured), null);
        WorkflowRun run = executor.createRun(context("wf-history"), "conv-history");

        List<Object> frames = drain(run.astream(Map.of(
                "query", "本轮输入",
                "workflow_req_params",
                Map.of("conversation_history", List.of(
                        Map.of("role", "user", "content", "上一轮提问"),
                        Map.of("role", "assistant", "content", "上一轮回答"))))));

        assertThat(frames).hasSize(2);
        assertThat(captured.get()).isNotNull();
        List<BaseMessage> messages = captured.get().getMessages();
        // Before the fix workflow.stream(..., null) meant every node saw a null context and
        // LlmChainPrompt.getChatHistory returned empty → multi-turn prompts lost the history.
        assertThat(contents(messages)).contains("上一轮提问").contains("上一轮回答");
    }

    private static Workflow capturingGraph(AtomicReference<ModelContext> captured) {
        Workflow workflow = new Workflow();
        workflow.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        workflow.addWorkflowComp("capture", capturingComponent(captured), Map.of(), null);
        workflow.setEndComp("end", FlowEndNode.fromConfigs("end",
                        Map.of("responseTemplate", "{{result}}")),
                Map.of("userFields", Map.of("result", "${capture.result}")), null);
        workflow.addConnection("start", "capture");
        workflow.addConnection("capture", "end");
        return workflow;
    }

    private static ComponentComposable capturingComponent(AtomicReference<ModelContext> captured) {
        return new ComponentComposable() {
            @Override
            public Executable<?, ?> toExecutable() {
                return new Executable<>() {
                    @Override
                    public Object onInvoke(Object input, BaseSession session, Object... args) {
                        // Vertex passes the request context as the sole kwargs entry
                        // (Executable.onInvoke(inputs, session, context)).
                        if (args.length > 0 && args[0] instanceof ModelContext modelContext) {
                            captured.set(modelContext);
                        }
                        return Map.of("result", "ok");
                    }
                };
            }
        };
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> out = new ArrayList<>();
        while (frames.hasNext()) {
            out.add(frames.next());
        }
        return out;
    }
}
