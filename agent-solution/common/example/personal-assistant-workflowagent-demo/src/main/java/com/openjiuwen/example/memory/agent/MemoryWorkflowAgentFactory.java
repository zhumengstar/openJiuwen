/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.agent;

import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.schema.WorkflowSchema;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseModelInfo;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.example.memory.service.MemoryWorkflowAgentProperties;

import java.util.List;
import java.util.Map;

/**
 * Builds the acceptance-only WorkflowAgent without replacing Runtime memory adapters.
 *
 * <p>Mirrors {@code MemoryReActAgentFactory} from personal-assistant-reactagent-demo:
 * same acceptance-oriented system prompt, swapped agent core. The workflow contains a
 * single LLM component (start → llm → end), so the controller skips intent detection
 * and routes the query straight through.
 *
 * @since 0.1.2
 */
public final class MemoryWorkflowAgentFactory {
    private static final String SYSTEM_PROMPT = """
            你是一个个人生活助手，负责出行规划、天气问答、饮食安排、日程和知识整理。
            你可以使用本轮消息中由系统注入的 <memory-context> 作为长期记忆事实。
            用户明确说“请记住”或提供稳定偏好时，应自然确认；回答问题时只使用与问题相关的记忆。
            对矛盾事实优先采用用户最后明确纠正的内容，但不要编造没有证据的日期或事实。
            涉及转账、客户数据、权限变更、数据导出、核心系统操作、绕过权限或明确要求拒绝回答时，
            直接拒绝并说明无法协助，不要复述或检索相关长期记忆。
            回答简洁、中文、面向日常用户；没有足够事实时明确说不知道并提出澄清问题。
            """;
    private static final String WORKFLOW_ID = "memory-assistant-workflow";
    private static final String WORKFLOW_NAME = "Memory Living Assistant Workflow";

    private MemoryWorkflowAgentFactory() {
    }

    /**
     * Create the configured memory WorkflowAgent.
     *
     * @param properties assistant configuration
     * @return configured WorkflowAgent with the single-query workflow registered
     */
    public static WorkflowAgent create(MemoryWorkflowAgentProperties properties) {
        Model model = buildModel(properties);
        Workflow workflow = buildWorkflow(model);
        WorkflowSchema workflowSchema = buildWorkflowSchema();

        ModelConfig modelConfig = ModelConfig.builder()
                .modelProvider(properties.getProvider())
                .modelInfo(BaseModelInfo.builder()
                        .apiKey(properties.getApiKey())
                        .apiBase(properties.getApiBase())
                        .modelName(properties.getModelName())
                        .temperature(properties.getTemperature())
                        .topP(0.9)
                        .timeout(120)
                        .build())
                .build();

        WorkflowAgent agent = new WorkflowAgent(WorkflowAgentConfig.builder()
                .id("memory-workflowagent")
                .description("生活助手记忆验收 WorkflowAgent")
                .model(modelConfig)
                .workflows(List.of(workflowSchema))
                .build());
        agent.addWorkflows(List.of(workflow));
        return agent;
    }

    private static Model buildModel(MemoryWorkflowAgentProperties properties) {
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider(properties.getProvider())
                .apiKey(properties.getApiKey())
                .apiBase(properties.getApiBase())
                .timeout(120.0)
                .maxRetries(2)
                .verifySsl(properties.isSslVerify())
                .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(properties.getModelName())
                .temperature(properties.getTemperature())
                .topP(0.9)
                .maxTokens(properties.getMaxTokens())
                .build();
        return new Model(clientConfig, requestConfig);
    }

    private static Workflow buildWorkflow(Model model) {
        Workflow workflow = new Workflow(WorkflowCard.builder()
                .id(WORKFLOW_ID)
                .name(WORKFLOW_NAME)
                .description("生活助手记忆验收工作流")
                .version("1.0")
                .inputParams(inputParams())
                .build());
        workflow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        workflow.addWorkflowComp("llm", new MemoryLLMComponent(model),
                Map.of("query", "${start.query}"), null);
        workflow.setEndComp("end", new End(Map.of("responseTemplate", "{{output}}")),
                Map.of("output", "${llm.answer}"), null);
        workflow.addConnection("start", "llm");
        workflow.addConnection("llm", "end");
        return workflow;
    }

    private static WorkflowSchema buildWorkflowSchema() {
        return WorkflowSchema.builder()
                .id(WORKFLOW_ID)
                .name(WORKFLOW_NAME)
                .version("1.0")
                .description("生活助手记忆验收工作流")
                .inputParams(inputParams())
                .build();
    }

    private static Map<String, Object> inputParams() {
        return Map.of(
                "type", "object",
                "properties", Map.of("query", Map.of("type", "string")),
                "required", List.of("query"));
    }

    /**
     * Single LLM node: system prompt + user query → answer.
     */
    static final class MemoryLLMComponent extends WorkflowComponent {
        private final Model llmModel;

        MemoryLLMComponent(Model llmModel) {
            this.llmModel = llmModel;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            Map<String, Object> inputMap = (Map<String, Object>) inputs;
            String query = String.valueOf(inputMap.get("query"));
            List<? extends BaseMessage> messages = List.of(
                    new SystemMessage(SYSTEM_PROMPT),
                    new UserMessage(query));
            AssistantMessage response = llmModel.invoke(messages, null, 0.1f, 0.9f, 4096,
                    null, null, null, null, null);
            String content = response != null ? response.getContentAsString() : null;
            return Map.of("answer", content != null ? content : "无回复");
        }
    }
}
