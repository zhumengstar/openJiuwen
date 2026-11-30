/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import com.openjiuwen.example.concurrency.agent.ConcurrencyAgentDefinition;
import com.openjiuwen.example.concurrency.agent.ConcurrencyDemoAgentFactory;
import com.openjiuwen.example.concurrency.agent.ConcurrencyInterruptRail;
import com.openjiuwen.example.concurrency.agent.ConcurrencyTools;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.List;

/**
 * DFX-002 concurrency/throttling demo runtime (single-service SUT, default port 18210).
 *
 * <p>DFX-002 已合入：注册 {@link ConcurrencyAgentFactory}（{@link AgentFactory} SPI）后，
 * {@code ConcurrencyAutoConfiguration} 自动装配 {@code TaskAdmissionControl}（准入限流）、
 * {@code TaskQuotaTracker}（活跃任务查询）、{@code AgentInstanceManager}（per-Task 实例管理）。
 * Handler 用 {@link JiuwenCoreAgentExtHandler}，per-Task 模式下每个请求经准入放行后获取独立
 * Agent 实例，实现任务级并发隔离。配置见
 * {@code openjiuwen.service.concurrency.max-concurrent-tasks}（-1 表示不限额）。</p>
 *
 * @since 0.1.0
 */
@SpringBootApplication
@EnableConfigurationProperties(ConcurrencyRuntimeProperties.class)
public class ConcurrencyAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(ConcurrencyAgentApplication.class, args);
    }

    @Bean
    AgentFactory concurrencyAgentFactory(ConcurrencyRuntimeProperties properties) {
        return new ConcurrencyAgentFactory(definition(), tools(properties), rails(), properties.toRuntimeOptions());
    }

    @Bean
    AgentHandler concurrencyAgentHandler(ConcurrencyRuntimeProperties properties) {
        DeepAgent initialAgent = ConcurrencyDemoAgentFactory.create(definition(), tools(properties), rails(),
                properties.toRuntimeOptions());
        return new JiuwenCoreAgentExtHandler(initialAgent);
    }

    private static ConcurrencyAgentDefinition definition() {
        return new ConcurrencyAgentDefinition("concurrency-agent", "ConcurrencyAgent",
                "Handles echo / slow / confirm / fail deterministic tasks",
                "你是并发限流验收专员。根据用户输入中的触发词调用对应工具：echo: 调 echo，slow: 调 slow_task，"
                        + "confirm: 调 confirm_action，fail: 调 fail_task，delegate: 调 delegate_subagent。其余情况用中文简洁说明。",
                "target/concurrency-agent-workspace", false);
    }

    private static List<Object> tools(ConcurrencyRuntimeProperties properties) {
        return List.of(ConcurrencyTools.echo(), ConcurrencyTools.slowTask(properties.getSlowTaskMillis()),
                ConcurrencyTools.confirmAction(), ConcurrencyTools.failTask(), ConcurrencyTools.delegate());
    }

    private static List<Object> rails() {
        return List.of(new ConcurrencyInterruptRail.ConfirmationRail(),
                new ConcurrencyInterruptRail.DelegateRail());
    }
}
