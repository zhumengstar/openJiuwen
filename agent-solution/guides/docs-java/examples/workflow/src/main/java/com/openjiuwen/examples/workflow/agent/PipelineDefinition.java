/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.workflow.agent;

import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.component.BranchComponent;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.llm.LLMCompConfig;
import com.openjiuwen.core.workflow.component.llm.LLMComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerConfig;
import com.openjiuwen.core.workflow.component.tool.ToolComponent;
import com.openjiuwen.core.workflow.component.tool.ToolComponentConfig;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Defines the Workflow DAG without Spring or runtime dependencies.
 *
 * @since 2026-09-24
 */
public final class PipelineDefinition {
    /** AGENT_ID. */
    public static final String AGENT_ID = "pipeline";

    private PipelineDefinition() {
    }

    /**
     * Builds the pipeline WorkflowAgent with the LLM-transform DAG.
     *
     * @param apiKey    OpenAI 兼容端点的 API key
     * @param apiBase   OpenAI 兼容端点的 base url
     * @param modelName 目标模型名
     * @return 已装配 DAG 的 WorkflowAgent
     */
    public static WorkflowAgent create(String apiKey, String apiBase, String modelName) {
        WorkflowAgent agent = new WorkflowAgent(WorkflowAgentConfig.builder()
                .id(AGENT_ID)
                .description("LLM transform, validation, branch, and human or automatic completion")
                .build());
        agent.addWorkflows(List.of(buildWorkflow(apiKey, apiBase, modelName)));
        return agent;
    }

    static Workflow buildWorkflow(String apiKey, String apiBase, String modelName) {
        ModelClientConfig clientConfig = modelClientConfig(apiKey, apiBase);
        ModelRequestConfig requestConfig = modelRequestConfig(modelName);
        Workflow workflow = new Workflow(WorkflowCard.builder()
                .id(AGENT_ID)
                .name("Example pipeline")
                .version("1.0")
                .description("Minimal WorkflowAgent DAG")
                .build());

        workflow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        workflow.addWorkflowComp(
                "transform",
                transformComponent(clientConfig, requestConfig),
                Map.of("query", "${start.query}"),
                null);
        workflow.addWorkflowComp(
                "check",
                new ToolComponent(new ToolComponentConfig()).bindTool(new CheckTool()),
                Map.of("total", "${transform.total}"),
                null);
        workflow.addWorkflowComp(
                "route",
                branchComponent(),
                Map.of("risk", "${check.data.risk}"),
                null);
        workflow.addWorkflowComp(
                "confirm",
                questionerComponent(clientConfig, requestConfig),
                Map.of("summary", "${transform.summary}"),
                null);
        workflow.addWorkflowComp(
                "finish",
                finishComponent(clientConfig, requestConfig),
                Map.of("summary", "${transform.summary}"),
                null);
        workflow.setEndComp(
                "end",
                new End(),
                Map.of(
                        "manual_result", "${confirm.user_response}",
                        "auto_result", "${finish.text}"),
                null);

        workflow.addConnection("start", "transform");
        workflow.addConnection("transform", "check");
        workflow.addConnection("check", "route");
        workflow.addConnection("confirm", "end");
        workflow.addConnection("finish", "end");
        return workflow;
    }

    private static ModelClientConfig modelClientConfig(String apiKey, String apiBase) {
        return ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey(apiKey)
                .apiBase(apiBase)
                .verifySsl(true)
                .build();
    }

    private static ModelRequestConfig modelRequestConfig(String modelName) {
        return ModelRequestConfig.builder()
                .modelName(modelName)
                .temperature(0.0)
                .maxTokens(1024)
                .build();
    }

    private static LLMComponent transformComponent(
            ModelClientConfig clientConfig,
            ModelRequestConfig requestConfig) {
        LLMCompConfig config = new LLMCompConfig();
        config.setModelClientConfig(clientConfig);
        config.setModelConfig(requestConfig);
        config.setSystemPromptTemplate(new SystemMessage("Extract a numeric amount and return JSON."));
        config.setUserPromptTemplate(new UserMessage("Process: {{query}}"));
        config.setResponseFormat(new LinkedHashMap<>(Map.of("type", "json")));
        config.setOutputConfig(new LinkedHashMap<>(Map.of(
                "total", Map.of("type", "number", "description", "Extracted amount"),
                "summary", Map.of("type", "string", "description", "Summary"))));
        return new LLMComponent(config);
    }

    private static BranchComponent branchComponent() {
        BranchComponent branch = new BranchComponent();
        branch.addBranch("${check.data.risk} == \"high\"", "confirm", "high");
        branch.addBranch("true", "finish", "normal");
        return branch;
    }

    private static QuestionerComponent questionerComponent(
            ModelClientConfig clientConfig,
            ModelRequestConfig requestConfig) {
        QuestionerConfig config = new QuestionerConfig();
        config.setModelClientConfig(clientConfig);
        config.setModelConfig(requestConfig);
        config.setResponseType("reply_directly");
        config.setExtractFieldsFromResponse(false);
        config.setQuestionContent("Risk is high. Reply approved or explain the rejection.");
        return new QuestionerComponent(config);
    }

    private static LLMComponent finishComponent(
            ModelClientConfig clientConfig,
            ModelRequestConfig requestConfig) {
        LLMCompConfig config = new LLMCompConfig();
        config.setModelClientConfig(clientConfig);
        config.setModelConfig(requestConfig);
        config.setSystemPromptTemplate(new SystemMessage("Generate an approval report."));
        config.setUserPromptTemplate(new UserMessage("Summary: {{summary}}"));
        config.setResponseFormat(new LinkedHashMap<>(Map.of("type", "text")));
        config.setOutputConfig(new LinkedHashMap<>(Map.of(
                "text", Map.of("type", "string", "description", "Report"))));
        return new LLMComponent(config);
    }
}
