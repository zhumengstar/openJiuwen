/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationMethod;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C-6/C-7/D-16/C-5 parity against the Python oracle
 * {@code controller/task_planner/planning_modules/intention_detect_module.py}: 分类前缀与空回落
 * ({@code get_function_category_info}), 指定意图两条件匹配 ({@code _handle_specified_intent}:
 * {@code == name} 或描述包含 specifiedIntent), 与历史渲染 ({@code create_intention_detect_llm_input}
 * 的 ROLE_MAP + 全角冒号 + 10 条截断), 以及粗粒度 WORKFLOW 方法 ({@code _detect_intent_with_coarse_
 * grained_method}: end 帧 user_fields.intent_id → {@code _resolve_route_key} → 工作流名)。
 *
 * @since 0.1.1
 */
class IntentionDetectModuleParityTest {
    private static IntentionDetectModule module(ContextManager cm) {
        ControllerConfig config = new ControllerConfig();
        return new IntentionDetectModule(config, null, cm, null);
    }

    private static GlobalIntentConfig globalIntent(String name, String description) {
        return new GlobalIntentConfig(name, "gi-1", description, null, null, false, null);
    }

    /**
     * 捕获送进 LLM 的消息文本,返回 user prompt(末条消息)以便断言。
     *
     * @param cm 上下文管理器(提供待渲染的对话历史)
     * @return 本次检测送进 LLM 的全部消息文本,末条为 user prompt
     */
    private static List<String> capturePrompts(ContextManager cm) {
        List<String> prompts = new ArrayList<>();
        IntentDetectionLlmDetector.ModelInvoker llm = messages -> {
            for (BaseMessage message : messages) {
                prompts.add(String.valueOf(message.getContent()));
            }
            return "{\"class\": \"分类1\"}";
        };
        IntentionDetectModule m = new IntentionDetectModule(new ControllerConfig(), llm, cm, null);
        m.detectIntentWithLlm(List.of(), false);
        return prompts;
    }

    @Test
    void categoryInfoCarriesPrefixAndEmptyFallback() {
        ContextManager cm = new ContextManager(null);
        String info = module(cm).getFunctionCategoryInfo(List.of(), false);
        // 分类1(默认意图)恒在:分类1: 意图不明
        assertThat(info).startsWith("分类1: 意图不明");
        assertThat(info.split("\n")).allMatch(line -> line.startsWith("分类"));
    }

    @Test
    void specifiedIntentMatchesNameOrDescriptionContainsIt() {
        ContextManager cm = new ContextManager(null);
        ControllerConfig config = new ControllerConfig();
        config.getGlobalIntents().add(globalIntent("查询订单", "查询订单"));
        IntentionDetectModule m = new IntentionDetectModule(config, null, cm, null);
        // oracle: specified_intent == name or specified_intent in description
        // (Python `in` 为子串测试 ⇒ 描述包含 specifiedIntent,非反向)
        assertThat(m.handleSpecifiedIntent("查询订单", List.of())).contains("查询订单"); // == name
        assertThat(m.handleSpecifiedIntent("订单", List.of())).contains("查询订单"); // 描述 "查询订单" 的子串 → 命中
        // 反向(请求串把描述整段包住)oracle 不命中:"我想查询订单" 既不等 name 也不是描述的子串
        assertThat(m.handleSpecifiedIntent("我想查询订单", List.of())).isEmpty();
    }

    @Test
    void latestPendingIntentIsReusedForStructuredAndLatestIntentInput() {
        // 恢复轮：JSON 表单回填走结构化判据；A2A/群组恢复轮由适配层注入
        // workflow_req_params.intent=LATEST（含自然语言 questioner 回复），走 LATEST 分支。
        // 本模块没有 intent 工作流也没有 LLM：若继续默认识别会抛
        // WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR，返回 latestIntent 即证明短路生效。
        ContextManager cm = new ContextManager(new ControllerConfig());
        cm.addUserMessage("{\"custName\":\"李四\"}", null, true);
        IntentionDetectModule m = new IntentionDetectModule(new ControllerConfig(), null, cm, null);

        assertThat(m.invoke(List.of(), "task-1", false, "转账工作流")).isEqualTo("转账工作流");
        assertThat(cm.getLatestIntent()).contains("转账工作流");

        cm.setGlobalVariables(WorkflowConstants.INTENT, "LATEST");
        cm.addUserMessage("给自己尾号7185的卡转", null, true);
        assertThat(m.invoke(List.of(), "task-1", false, "转账工作流"))
                .as("INTENT=LATEST resume must also cover natural-language questioner replies")
                .isEqualTo("转账工作流");
    }

    @Test
    void chatHistoryRenderedWithRoleMapAndFullWidthColon() {
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("你好", null, true);
        cm.addAssistantMessage("在的", null, null);
        List<String> prompts = capturePrompts(cm);
        assertThat(prompts).isNotEmpty();
        // ROLE_MAP: user→用户, assistant→助手 + 全角冒号(oracle f"{role}：{content}")
        String userPrompt = prompts.get(prompts.size() - 1);
        assertThat(userPrompt).contains("用户：你好").contains("助手：在的");
    }

    @Test
    void chatHistoryKeepsOnlyLastTenEntries() {
        ContextManager cm = new ContextManager(null);
        for (int i = 1; i <= 6; i++) {
            cm.addUserMessage("u" + i, null, true);
            cm.addAssistantMessage("a" + i, null, null);
        }
        List<String> prompts = capturePrompts(cm);
        String userPrompt = prompts.get(prompts.size() - 1);
        // oracle chat_history[-intent_config.chat_history_max_turn:] → 12 条只渲染尾部 10 条
        assertThat(userPrompt).contains("用户：u2").doesNotContain("u1").doesNotContain("a1");
    }

    @Test
    void coarseGrainedWorkflowMethodMapsIntentIdToWorkflow() {
        // intent 工作流(configName=iwf-1)+ 普通工作流 a(GENERAL)挂进配置
        ControllerConfig config = new ControllerConfig();
        WorkflowConfig intentWf = new WorkflowConfig();
        intentWf.setConfigName("iwf-1");
        intentWf.setWorkflowIr(Map.of("workflowId", "wf-iwf", "workflowName", "意图识别流"));
        config.getIntentWorkflows().add(intentWf);
        WorkflowConfig normal = new WorkflowConfig();
        normal.setConfigName("a");
        normal.setWorkflowIr(Map.of("workflowId", "wf-a", "workflowName", "查订单"));
        config.getWorkflows().add(normal);
        IntentIdentificationConfig ii = new IntentIdentificationConfig();
        ii.setMethod(IntentIdentificationMethod.WORKFLOW);
        ii.setId("iwf-1");
        config.setIntentIdentification(ii);
        // config(含 intentIdentification)建好后再建 ContextManager,intent 工作流才会挂载
        ContextManager full = new ContextManager(config);

        // executor:end 帧 user_fields 携带 intent_id="2"(分类2 → 查订单)
        Map<String, Object> endData = new LinkedHashMap<>();
        endData.put("node_type", "end");
        endData.put("user_fields", Map.of("intent_id", "2"));
        StubIntentExecutor exec = new StubIntentExecutor(new StreamData(0, "finish", endData, "exec"));
        IntentionDetectModule m = new IntentionDetectModule(config, null, full, exec);
        full.getMessages().clear(); // ContextManager(config) 只建 context,历史另灌
        full.addUserMessage("查订单", null, true);

        String intentFunction = m.invoke(List.of(), "task-1", false, null);
        assertThat(intentFunction).isEqualTo("查订单");
    }

    /** 仿 ControllerModeLoopTest.StubExecutor — 回放固定帧的意图工作流执行器。 */
    private static final class StubIntentExecutor implements ControllerWorkflowExecutor {
        private final List<Object> frames = new ArrayList<>();

        StubIntentExecutor(StreamData... frames) {
            for (StreamData frame : frames) {
                this.frames.add(frame);
            }
        }

        @Override
        public WorkflowRun createRun(WorkflowContext context, String conversationId) {
            return new StubIntentRun(frames);
        }

        @Override
        public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
            return new StubIntentRun(frames);
        }
    }

    private static final class StubIntentRun implements WorkflowRun {
        private final List<Object> frames;

        StubIntentRun(List<Object> frames) {
            this.frames = frames;
        }

        @Override
        public Iterator<Object> astream(Map<String, Object> workflowInput) {
            return frames.iterator();
        }

        @Override
        public Object getWorkflowState() {
            return Map.of("checkpoint", 1);
        }

        @Override
        public String getExecuteStatus() {
            return "running";
        }

        @Override
        public Map<String, Object> getRuntimeContext() {
            return Map.of();
        }

        @Override
        public void cleanup(boolean preserveState) {
            // no-op
        }
    }
}
