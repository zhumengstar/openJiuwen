/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import com.openjiuwen.example.concurrency.agent.ConcurrencyAgentDefinition;
import com.openjiuwen.example.concurrency.agent.ConcurrencyAgentRuntimeOptions;
import com.openjiuwen.example.concurrency.agent.ConcurrencyDemoAgentFactory;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * DFX-002 per-Task {@link AgentFactory} SPI 实现：每次 {@link #create()} 返回一个全新且
 * 已初始化的 {@link DeepAgent}，供 {@code AgentInstanceManager} 在并发准入放行后按
 * conversationId 分发，实现任务级隔离。
 *
 * <p><strong>V1 线程安全</strong>：{@code create()} 用 {@link ReentrantLock} 串行化，因为
 * {@code HarnessFactory.createDeepAgent()} 会写 agent-core-java 的全局
 * {@code ResourceMgr.idToCard} / {@code ToolMgr.mcpServerNameToIds} 等 {@code HashMap}
 * （非线程安全，见测试文档 T-01 / S 系列）。Agent 执行（LLM / 工具调用）在锁外并行。</p>
 *
 * @since 0.1.0
 */
public class ConcurrencyAgentFactory implements AgentFactory {
    private static final Logger log = LoggerFactory.getLogger(ConcurrencyAgentFactory.class);

    private final Lock creationLock = new ReentrantLock();
    private final ConcurrencyAgentDefinition definition;
    private final List<Object> tools;
    private final List<Object> rails;
    private final ConcurrencyAgentRuntimeOptions options;

    public ConcurrencyAgentFactory(ConcurrencyAgentDefinition definition, List<Object> tools, List<Object> rails,
            ConcurrencyAgentRuntimeOptions options) {
        this.definition = definition;
        this.tools = tools;
        this.rails = rails;
        this.options = options;
    }

    @Override
    public Object create() {
        creationLock.lock();
        try {
            log.info("ConcurrencyAgentFactory creating per-Task DeepAgent, agentId={}", definition.id());
            DeepAgent agent = ConcurrencyDemoAgentFactory.create(definition, tools, rails, options);
            boolean initialized = false;
            try {
                agent.ensureInitialized();
                initialized = true;
            } finally {
                if (!initialized) {
                    agent.destroy();
                }
            }
            return agent;
        } finally {
            creationLock.unlock();
        }
    }

    @Override
    public void destroy(Object agent) {
        if (agent instanceof DeepAgent deepAgent) {
            log.info("ConcurrencyAgentFactory destroying DeepAgent, agentId={}", definition.id());
            deepAgent.destroy();
        }
    }
}
