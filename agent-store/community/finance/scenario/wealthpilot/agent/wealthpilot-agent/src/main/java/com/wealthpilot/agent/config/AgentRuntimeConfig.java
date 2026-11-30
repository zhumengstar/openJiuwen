/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.config;

import com.wealthpilot.agent.registry.McpRegistry;
import com.wealthpilot.agent.registry.ModelRegistry;
import com.wealthpilot.agent.runtime.deep.AgentEventMapper;
import com.wealthpilot.agent.runtime.deep.AgentStreamFactory;
import com.wealthpilot.agent.runtime.deep.DeepAgentRuntime;
import com.wealthpilot.agent.runtime.deep.SystemPromptBuilder;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.repository.MessageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import reactor.core.scheduler.Scheduler;

/**
 * DeepAgentRuntime 装配（取代旧 AgentConfig + OpenJiuwenAgentConfig）。
 *
 * <p>提供 AgentStreamFactory（默认直调 HarnessFactory）、DeepAgentRuntime bean，以及启动预热
 * 监听（ApplicationReadyEvent → runtime.warmUp()，对齐 Python lifespan warm_up；失败仅告警
 * 不阻塞启动）。</p>
 *
 * <p>SSE 泵送 Scheduler：{@code agentStreamScheduler} 由 boot 模块 AgentStreamExecutorConfig
 * 提供（专用 ThreadPoolTaskExecutor：core4/max16/SynchronousQueue，打满拒绝 → controller 503）。
 * Phase 3a 留下的 boundedElastic 默认装配（TODO(3b)）已删除——普通 @Configuration 之间的
 * {@code @ConditionalOnMissingBean} 评估顺序不可靠，可能出现同名 bean 定义冲突。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Configuration
public class AgentRuntimeConfig {
    /**
     * agentStreamFactory.
     *
     * @return result
     */
    @Bean
    public AgentStreamFactory agentStreamFactory() {
        return new AgentStreamFactory.DefaultAgentStreamFactory();
    }

    /**
     * deepAgentRuntime.
     *
     * @param modelRegistry modelRegistry
     * @param mcpRegistry mcpRegistry
     * @param systemPromptBuilder systemPromptBuilder
     * @param agentEventMapper agentEventMapper
     * @param agentStreamFactory agentStreamFactory
     * @param properties properties
     * @param messageRepository messageRepository
     * @param agentStreamScheduler agentStreamScheduler
     * @return result
     */

    @Bean
    public DeepAgentRuntime deepAgentRuntime(ModelRegistry modelRegistry,
                                             McpRegistry mcpRegistry,
                                             SystemPromptBuilder systemPromptBuilder,
                                             AgentEventMapper agentEventMapper,
                                             AgentStreamFactory agentStreamFactory,
                                             WealthpilotProperties properties,
                                             MessageRepository messageRepository,
                                             @Qualifier("agentStreamScheduler") Scheduler agentStreamScheduler) {
        return new DeepAgentRuntime(modelRegistry, mcpRegistry, systemPromptBuilder, agentEventMapper,
                agentStreamFactory, properties, messageRepository, agentStreamScheduler);
    }

    /**
     * 启动预热：预注册 MCP 连接；失败仅告警不阻塞启动（对齐 Python lifespan warm_up 的容错）。
     *
     * @param event event
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnReady(ApplicationReadyEvent event) {
        try {
            event.getApplicationContext().getBean(DeepAgentRuntime.class).warmUp();
            log.info("AgentRuntime warmUp completed (MCP pre-registered)");
        } catch (RuntimeException e) {
            log.warn("AgentRuntime warmUp failed (startup continues): {}", e.toString());
        }
    }
}
