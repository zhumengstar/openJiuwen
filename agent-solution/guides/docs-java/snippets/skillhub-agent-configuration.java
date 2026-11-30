/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.skillhub;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * SkillHub 示例的 Agent 装配：两个 Bean 缺一不可。
 *
 * <p>① Agent 实例——未配置宿主 SysOperation 时使用 SkillHub 的本地通道兜底。
 * 若指定 sysOperationId，必须先注册对应通道；handler 直接持有 Agent 实例。
 *
 * <p>② ext handler——SkillHubManager 以 {@code @Autowired(required = false)}
 * 只注入 {@link JiuwenCoreAgentExtHandler}；基础 handler / agent-id 自动装配
 * 路径不会获得 SkillHub 能力。
 *
 * @since 2026-09-24
 */
@Configuration(proxyBeanMethods = false)
public class AgentConfiguration {
    /** Agent 标识。 */
    public static final String AGENT_ID = "assistant";

    @Value("${llm.api-key:}")
    private String apiKey;

    @Value("${llm.api-base:}")
    private String apiBase;

    @Value("${llm.model:gpt-4o-mini}")
    private String modelName;

    @Bean
    ReActAgent assistantAgent() {
        AgentCard card = AgentCard.builder()
                .id(AGENT_ID).name(AGENT_ID)
                .description("带 SkillHub 技能的问答助手")
                .build();
        ReActAgent agent = new ReActAgent(card);

        ReActAgentConfig config = ReActAgentConfig.builder()
                .promptTemplate(List.of(Map.of("role", "system",
                        "content", "你是一个简洁的助手。系统已为你注册了若干技能（skill），请优先使用它们。")))
                .maxIterations(12)
                // 未指定宿主通道，使用默认启用的本地通道兜底。
                .build()
                .configureModelClient("OpenAI", apiKey, apiBase, modelName, true);
        agent.configure(config);
        return agent;
    }

    @Bean
    AgentHandler assistantHandler(ReActAgent assistantAgent) {
        // SkillHub 注入点只在 ext handler 上；构造器只接受 Agent 实例，
        // 因此必须手动声明 Bean（agent-id 纯配置自动装配只覆盖基础 handler）
        return new JiuwenCoreAgentExtHandler(assistantAgent);
    }
}
