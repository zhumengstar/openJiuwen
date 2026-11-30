/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentcoreext.multi;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.SkillUseRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Three independent DeepAgent objects registered through the existing Handler SPI.
 *
 * @since 2026-09-10
 */
@SpringBootApplication
public class MultiAgentApplication {
    private static final String WORKFLOW_PROMPT = """
            你是 Agent A，是三轮远程 A2A 工作流的入口和最终总结者。
            首轮用户请求到达且还没有远端 pending task 时，必须调用名为 agent-b 的远程 A2A tool。
            调用 agent-b 时只传入 JSON 参数 remoteInput，值必须是用户本轮原始消息文本，不要改写。
            第二轮和第三轮用户输入由 runtime shadow task/resume 机制直接续传给 Agent B，不需要你主动处理。
            如果本轮输入是 runtime 注入的 Agent B 最终结果，不要再次调用 agent-b，直接用简短中文总结。
            """;

    // Matches the effective Agent A prompt in agentcore-ext-remote-a2a-tool-demo/application.yml.
    private static final String VERSATILE_PROMPT = """
            You are Agent A. When the user asks for banking workflow, external workflow,
            or remote business processing, choose the injected remote A2A tool whose
            description best matches that capability and call it with a JSON object containing remoteInput.
            For a single-person request, remoteInput must be the user's original message text copied unchanged.
            If that single-person message is a JSON string with query and intent fields, copy it exactly.
            When one user request asks for independent balance queries for multiple people,
            issue one independent remote tool call per person in the same assistant turn.
            For this multi-person case only, each remoteInput must be a JSON string with query and intent fields.
            Set query to only that person's balance request and intent to "查询账户余额".
            Each call must continue as its own multi-turn task.
            Do not combine multiple people into one remoteInput. A single-person request still uses one tool call.
            After the remote result is returned as the tool result, continue the final answer.
            """;

    public static void main(String[] args) {
        SpringApplication.run(MultiAgentApplication.class, args);
    }

    @Bean
    AgentHandler workflowHandler(Environment environment) {
        return new JiuwenCoreAgentExtHandler(buildAgent(environment, "agent-a-deepagent", "AgentADeepAgent",
                "Remote three-round workflow", WORKFLOW_PROMPT));
    }

    @Bean
    AgentHandler dataHandler(Environment environment) {
        return new JiuwenCoreAgentExtHandler(buildAgent(environment, "demo-data-core", "DataAnalyst",
                "Analyze supplied numeric data", """
                你是数据分析助手。根据用户给出的数据计算总量、均值、趋势，并说明计算依据。
                回答以 DATA_ANALYSIS 开头。数据不足时直接说明，不编造数据。
                独立完成分析，不调用远端工具，不进行转账工作流。
                """));
    }

    @Bean
    AgentHandler versatileHandler(Environment environment) {
        return new JiuwenCoreAgentExtHandler(buildAgent(
                environment, "agentcore-ext-deep-agent", "AgentCoreExtDeepAgent",
                "DeepAgent runtime with remote A2A tool injection", VERSATILE_PROMPT));
    }

    @Bean
    HostedAgentDefinitions hostedAgents(@Qualifier("workflowHandler") AgentHandler workflow,
            @Qualifier("dataHandler") AgentHandler data, @Qualifier("versatileHandler") AgentHandler versatile,
            Environment environment) {
        return HostedAgentDefinitions.builder()
                .add("deepagent-workflow", workflow)
                .add("data-assistant", data)
                .add("banking-assistant", versatile)
                .defaultAgent(environment.getProperty("HOSTED_DEFAULT_AGENT", "banking-assistant"))
                .build();
    }

    private static DeepAgent buildAgent(Environment environment, String coreId, String name,
            String description, String prompt) {
        String apiKey = environment.getRequiredProperty("DEEPSEEK_API_KEY");
        if (apiKey.isBlank()) {
            throw new IllegalStateException("DEEPSEEK_API_KEY is required");
        }
        String workspacePath = Path.of(environment.getProperty("MULTI_AGENT_WORKSPACE", "target/workspaces"), coreId)
                .toString();
        boolean isVersatile = "agentcore-ext-deep-agent".equals(coreId);
        var configBuilder = DeepAgentConfig.builder()
                .systemPrompt(prompt)
                .maxIterations(8)
                .enableTaskLoop(true)
                .completionTimeout(600.0)
                .workspacePath(workspacePath)
                .model(Map.of("model", environment.getProperty("DEEPSEEK_MODEL", "deepseek-chat"),
                        "temperature", isVersatile ? 0.2 : 0.0, "top_p", 0.8))
                .backend(Map.of("provider", "OpenAI", "api_key", apiKey,
                        "api_base", environment.getProperty("DEEPSEEK_BASE_URL", "https://api.deepseek.com"),
                        "verify_ssl", true, "timeout", 120));
        if (isVersatile) {
            List<String> skillDirectories = List.of(environment.getProperty("DEEP_AGENT_SKILLS_DIR",
                    "../agentcore-ext-remote-a2a-tool-demo/skills"));
            configBuilder.skillDirectories(skillDirectories).skillMode("all")
                    .rails(List.of(new SkillUseRail(skillDirectories, "all")));
        }
        DeepAgentConfig config = configBuilder.build();
        Workspace workspace = Workspace.builder().rootPath(workspacePath).language("zh-CN").build();
        AgentCard card = AgentCard.builder().id(coreId).name(name).description(description).build();
        return new DeepAgent(card, config, workspace);
    }
}
