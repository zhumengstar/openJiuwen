/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.skillhub;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.LlmProperties;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;

/**
 * Demo that exercises the SkillHub chain end to end:
 * <ul>
 *   <li>enables the FEAT-072 managed publication chain (catalog, manifest store, publication
 *       coordinator, sync service, management endpoints) through
 *       {@code SkillSyncAutoConfiguration}</li>
 *   <li>assembles a ReActAgent whose request path triggers
 *       {@code SkillHubManager.register(agent)} so the published snapshot is refreshed into the
 *       agent's core SkillManager before the prompt is built</li>
 *   <li>registers a LOCAL sysop channel under the agent's {@code sysOperationId}, the way a
 *       deployed service registers its own channel; {@code LocalSysOpFallback} binds that host
 *       channel and fails closed when a configured id is not registered</li>
 * </ul>
 *
 * @since 2026-07-15
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
@EnableConfigurationProperties({MiddlewareProperties.class, LlmProperties.class})
public class SkillHubRuntimeDemoApplication {
    private static final String AGENT_ID = "demo-skillhub-runtime-agent";

    public static void main(String[] args) {
        SpringApplication.run(SkillHubRuntimeDemoApplication.class, args);
    }

    /**
     * Demo agent. Exposed as its own bean so tests can assert the real core SkillManager state
     * (names, descriptions, directories, update timestamps) against the published manifest.
     *
     * @param llmProperties the LLM configuration properties
     * @param llmConfigResolver resolves the effective LLM configuration
     * @return the configured ReActAgent
     */
    @Bean
    @ConditionalOnProperty(name = "openjiuwen.service.llm.api-key")
    ReActAgent demoSkillHubAgent(LlmProperties llmProperties, LlmConfigResolver llmConfigResolver) {
        if (llmProperties.getSystemPrompt() == null || llmProperties.getSystemPrompt().isBlank()) {
            llmProperties.setSystemPrompt("你是一个通用助手。系统已通过 SkillHub 为你注册了若干技能（skill）。" + "请优先调用已注册的技能来回答用户问题。");
        }
        ResolvedLlmConfig llmConfig = llmConfigResolver.resolveRequired();
        ReActAgent agent = SkillHubAgentFactory
                .build(
                AGENT_ID, "SkillHub Runtime Demo" + " Agent", "ReAct agent with SkillHub-downloaded skills", llmConfig);
        registerLocalSysOperation();
        // BaseAgent.lazyInitSkill() reflects config.getSysOperationId(); FEAT-072's
        // LocalSysOpFallback binds the registered channel below and initializes the skill
        // subsystem before skills are registered on the request thread.
        if (agent.getConfig() instanceof ReActAgentConfig reactConfig) {
            reactConfig.setSysOperationId(AGENT_ID);
        }
        return agent;
    }

    /**
     * Handler over the demo agent. {@code SkillHubManager}, {@code SkillInvocationGuard},
     * {@code LocalSysOpFallback} and any business {@code SkillInvocationResource} are injected
     * through their own {@code @Autowired} setters, so this demo exercises the same production
     * wiring as a deployed service.
     *
     * @param agent the demo agent
     * @return the assembled AgentHandler
     */
    @Bean
    @ConditionalOnProperty(name = "openjiuwen.service.llm.api-key")
    AgentHandler agentHandler(ReActAgent agent) {
        return new JiuwenCoreAgentExtHandler(agent);
    }

    /**
     * Registers the LOCAL execution/metadata channel this demo names on its agent. A real service
     * does the equivalent in its own lifecycle (EDP registers a SANDBOX channel in
     * {@code SandboxInitHook}).
     */
    private static void registerLocalSysOperation() {
        if (Runner.resourceMgr().getSysOperation(AGENT_ID) != null) {
            return;
        }
        var result = Runner.resourceMgr()
                .addSysOperation(
                SysOperationCard.builder().id(AGENT_ID).name(AGENT_ID).mode(OperationMode.LOCAL)
                .workConfig(
                LocalWorkConfig.builder()
                .workDir(Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().toString()).build())
                .build());
        if (result == null || result.isError() || Runner.resourceMgr().getSysOperation(AGENT_ID) == null) {
            throw new IllegalStateException("demo LOCAL sysop channel registration failed");
        }
    }
}
