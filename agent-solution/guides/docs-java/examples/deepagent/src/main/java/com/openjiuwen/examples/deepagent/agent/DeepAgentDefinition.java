/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.deepagent.agent;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.TaskCompletionRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Defines the DeepAgent task loop and workspace semantics.
 *
 * @since 2026-09-24
 */
public final class DeepAgentDefinition {
    /** AGENT_ID. */
    public static final String AGENT_ID = "notes-deep";

    private DeepAgentDefinition() {
    }

    /**
     * Builds the DeepAgent semantic object graph with workspace tools and rails.
     *
     * @param apiKey        OpenAI 兼容端点的 API key
     * @param apiBase       OpenAI 兼容端点的 base url
     * @param modelName     目标模型名
     * @param workspaceRoot 工作区目录（不存在时自动创建）
     * @return 配置完毕、可注入服务层的 DeepAgent 实例
     */
    public static DeepAgent create(
            String apiKey,
            String apiBase,
            String modelName,
            Path workspaceRoot) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        TaskCompletionRail completionRail = new TaskCompletionRail(
                "Maintain workspace artifacts for the request: {query}",
                "ARTIFACTS_READY",
                1,
                false,
                3,
                300.0,
                List.of());

        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt("Maintain Markdown artifacts inside the assigned workspace. "
                        + "Read the file after writing and signal completion only after verification.")
                .maxIterations(8)
                .enableTaskLoop(true)
                .completionTimeout(300.0)
                .workspacePath(root.toString())
                .language("cn")
                .restrictToWorkDir(true)
                .tools(WorkspaceFileTools.create(root))
                .rails(List.of(completionRail))
                .model(Map.of(
                        "model", modelName,
                        "temperature", 0.1,
                        "top_p", 0.8))
                .backend(Map.of(
                        "provider", "OpenAI",
                        "api_key", apiKey,
                        "api_base", apiBase,
                        "verify_ssl", true,
                        "timeout", 120L))
                .build();
        Workspace workspace = Workspace.builder()
                .rootPath(root.toString())
                .language("cn")
                .build();
        AgentCard card = AgentCard.builder()
                .id(AGENT_ID)
                .name(AGENT_ID)
                .description("Task loop with restricted workspace tools")
                .build();

        DeepAgent agent = HarnessFactory.createDeepAgent(card, config, workspace);
        agent.ensureInitialized();
        return agent;
    }
}
