/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.mainplan;

import com.openjiuwen.example.travel.mainplan.a2a.response.RemoteCallbackConfiguration;
import com.openjiuwen.example.travel.mainplan.a2a.response.RemoteResponseAcceptanceConfiguration;
import com.openjiuwen.example.travel.mainplan.a2a.response.RemoteResponseConfiguration;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.example.travel.mainplan.prompt.MainPlanPromptBuilder;
import com.openjiuwen.example.travel.mainplan.rails.UserInputInterruptRail;
import com.openjiuwen.example.travel.mainplan.tools.RequestUserInputTool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Map;

/**
 * Travel mainplan agent — ReActAgent that loads the real main-plan system prompt and wires:
 * <ul>
 *   <li>{@link RequestUserInputTool} + {@link UserInputInterruptRail} — the user-input追问 chain</li>
 *   <li>A2A delegation to the remote trip agent — installed at runtime by
 *       {@code RemoteA2aToolInstaller} from {@code openjiuwen.service.a2a.remote-agents}
 *       (via {@link JiuwenCoreAgentExtHandler})</li>
 * </ul>
 *
 * @since 2026-07-09
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
@Import({RemoteResponseConfiguration.class, RemoteCallbackConfiguration.class,
        RemoteResponseAcceptanceConfiguration.class})
@EnableConfigurationProperties(TravelMainplanLlmProperties.class)
public class TravelMainplanApplication {
    private static final Logger log = LoggerFactory.getLogger(TravelMainplanApplication.class);
    private static final String AGENT_ID = "travel-mainplan";

    public static void main(String[] args) {
        SpringApplication.run(TravelMainplanApplication.class, args);
    }

    @Bean
    AgentHandler travelMainplanHandler(TravelMainplanLlmProperties props) {
        if (!props.isConfigured()) {
            log.warn("LLM not configured, agent boots but cannot serve real queries");
        }
        return new JiuwenCoreAgentExtHandler(buildMainplanAgent(props));
    }

    static ReActAgent buildMainplanAgent(TravelMainplanLlmProperties props) {
        AgentCard card = AgentCard.builder()
                .id(AGENT_ID).name(AGENT_ID)
                .description("差旅助手主规划智能体（直接委托行程和酒店智能体并汇总）")
                .build();
        ReActAgent agent = new ReActAgent(card);

        String systemPrompt = MainPlanPromptBuilder.build(props.getDefaultCity(), props.getTravelerName());
        TravelMainplanLlmProperties.Llm llm = props.getLlm();
        ReActAgentConfig config = ReActAgentConfig.builder()
                .maxIterations(llm.getMaxIterations())
                .promptTemplate(List.of(Map.of("role", "system", "content", systemPrompt)))
                .build()
                .configureModelClient(llm.getProvider(), llm.getApiKey(), llm.getApiBase(),
                        llm.getModelName(), llm.isSslVerify());
        agent.configure(config);

        registerTool(agent, new RequestUserInputTool());

        agent.registerRail(new UserInputInterruptRail());
        return agent;
    }

    /**
     * Register a real {@link Tool} so it is both executable (ResourceMgr) and visible to the
     * LLM (AbilityManager card). AbilityManager.add(card) alone only stores the schema; the
     * executor must also be registered via Runner.resourceMgr().addTool(...), or resume-time
     * execution throws "Tool instance not found in resource_mgr". Mirrors the ascend helper:
     * defensive removeTool first (clears any leftover instance), then addTool + card add.
     *
     * @param agent the ReAct agent whose ResourceMgr and AbilityManager the tool is registered into
     * @param tool  the tool to register (executor + card)
     */
    private static void registerTool(ReActAgent agent, Tool tool) {
        String agentId = agent.getCard().getId();
        Runner.resourceMgr().removeTool(tool.getCard().getId(), agentId, TagMatchStrategy.ALL, true);
        Runner.resourceMgr().addTool(tool, agentId);
        agent.getAbilityManager().add(tool.getCard());
    }
}
