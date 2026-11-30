/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.multiagent.core.ConversationHistory;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C-10/M-4 parity:astream 注入请求携带的 workflow_chat_history 并回填 controller 全局变量。
 *
 * @since 0.1.1
 */
class ControllerAgentHistoryTest {
    @Test
    void astreamInjectsRequestChatHistoryAndBackfillsGlobalVariables() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");

        // 请求:runtime_context.agent_workflow_context.workflow_chat_history + 空值 global_variables
        Map<String, Object> globalVariables = new LinkedHashMap<>();
        globalVariables.put("city", "");
        globalVariables.put("tenant", "请求值");
        Map<String, Object> reqParams = new LinkedHashMap<>();
        reqParams.put("global_variables", globalVariables);
        Map<String, Object> awc = new LinkedHashMap<>();
        awc.put("workflow_chat_history", List.of(Map.of("role", "user", "content", "上一轮问题",
                "tool_calls", List.of(), "extra_unknown_key", "x")));
        awc.put(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, reqParams);
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("conversation_id", "c1");
        runtimeContext.put("agent_workflow_context", awc);

        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), null);
        // controller 全局变量必须落在 agent 自己的 ContextManager 上(构造器内建,
        // 外部 new 的实例不会被 agent 使用)
        Map<String, Object> controllerVars = new LinkedHashMap<>();
        controllerVars.put("city", "北京");
        controllerVars.put("tenant", "t1");
        agent.getContextManager().setGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, controllerVars);
        agent.getContextManager().getMessages().clear();
        agent.astream(Map.of("query", "hi"), Map.of("runtime_context", runtimeContext));

        // 历史已灌入(未知键被归一丢弃)——注入的请求历史排在本轮 user 消息之前
        assertThat(agent.getContextManager().getMessages()).isNotEmpty();
        assertThat(agent.getContextManager().getMessages().get(0))
                .containsEntry("role", "user").containsEntry("content", "上一轮问题")
                .doesNotContainKey("extra_unknown_key");
        // controller 全局变量回填请求的空值键(oracle update_controller_global_variables)
        assertThat(globalVariables).containsEntry("city", "北京");
        // 请求已有非空值不被覆盖(仅缺失/None/空串回填)
        assertThat(globalVariables).containsEntry("tenant", "请求值");
    }

    @Test
    void astreamInjectsConversationHistoryObjectVerbatim() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");

        // 生产路径:control agent 的 prepareAgentInputs 聚合好的 ConversationHistory 对象
        // (已按 ConversationMessage 键集归一),此处按原样灌入而非再归一
        ConversationHistory history = new ConversationHistory(List.of(
                Map.of("role", "user", "content", "第一轮问题"),
                Map.of("role", "assistant", "content", "第一轮回答", "agent_id", "a1")));
        Map<String, Object> awc = new LinkedHashMap<>();
        awc.put("workflow_chat_history", history);
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("conversation_id", "c1");
        runtimeContext.put("agent_workflow_context", awc);

        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), null);
        agent.getContextManager().getMessages().clear();
        agent.astream(Map.of("query", "hi"), Map.of("runtime_context", runtimeContext));

        // 两条历史按序落入 ContextManager,且排在本轮 user 消息之前
        assertThat(agent.getContextManager().getMessages()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(agent.getContextManager().getMessages().get(0))
                .containsEntry("role", "user").containsEntry("content", "第一轮问题");
        assertThat(agent.getContextManager().getMessages().get(1))
                .containsEntry("role", "assistant").containsEntry("content", "第一轮回答")
                .containsEntry("agent_id", "a1");
    }

    private static final class NoopExecutor implements ControllerWorkflowExecutor {
        @Override
        public WorkflowRun createRun(WorkflowContext context, String id) {
            return runOf();
        }

        @Override
        public WorkflowRun resumeRun(WorkflowContext context, String id, Object checkpoint) {
            return runOf();
        }

        private WorkflowRun runOf() {
            return new WorkflowRun() {
                @Override
                public Iterator<Object> astream(Map<String, Object> input) {
                    return List.<Object>of().iterator();
                }

                @Override
                public Object getWorkflowState() {
                    return null;
                }

                @Override
                public String getExecuteStatus() {
                    return "finished";
                }

                @Override
                public Map<String, Object> getRuntimeContext() {
                    return Map.of();
                }

                @Override
                public void cleanup(boolean preserveState) {
                }
            };
        }
    }
}
