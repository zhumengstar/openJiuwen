/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-Task Agent factory for DFX-002 concurrency mode.
 *
 * <p>Creates fresh {@link DeepAgent} instances using {@link HarnessFactory},
 * then applies the same business initialization (skills, enhancers, scripts)
 * as the singleton agent via {@link EdpaExtHandler#initPerTaskAgent}.
 *
 * <p>Instances are built from the original (pre-enrichment) DeepAgentConfig so
 * each per-task agent owns its rail and tool instances instead of reusing the
 * ones materialized into the startup singleton's enriched config.
 *
 * <p><strong>Thread safety</strong>: {@code create()} runs fully concurrent.
 * Safety relies on agent-core-java 0.1.16 (DFX-005 PR-1): ResourceMgr
 * structureLock with owner-based registration, ToolMgr concurrent maps with
 * per-server MCP slot locks, and synchronized CallbackFramework
 * (un)registration. The former V1 creation lock (plain-HashMap races) is
 * obsolete against that core and was removed; the removal is verified by
 * {@code EdpAgentFactoryConcurrentCreationStressTest} (16x300 concurrent
 * create-init-destroy cycles: zero failures vs ~2% CME/NPE on 0.1.15).
 * {@code destroy()} remains lock-free as before.
 *
 * @since 0.1.2
 */
public class EdpAgentFactory implements AgentFactory {
    private static final Logger log = LoggerFactory.getLogger(EdpAgentFactory.class);

    private final EdpaExtHandler.InitResult initResult;
    private final AgentCard agentCard;
    private final DeepAgentConfig deepAgentConfig;

    /**
     * Creates a factory with the startup initialization result.
     *
     * @param initResult the InitResult from {@link EdpaExtHandler#performInit},
     *                   containing shared config and pre-computed enhancement data
     */
    public EdpAgentFactory(EdpaExtHandler.InitResult initResult) {
        this.initResult = initResult;
        this.agentCard = initResult.getDeepAgent().getCard();
        this.deepAgentConfig = initResult.getDeepAgentConfig();
    }

    @Override
    public Object create() {
        log.info("EdpAgentFactory creating per-Task DeepAgent, agentId={}", agentCard.getId());
        return createAgent();
    }

    /**
     * Creates and initializes a single DeepAgent instance with full business capabilities.
     *
     * <p>Runs without a factory-level lock; concurrency safety is provided by
     * agent-core-java (see class javadoc). Subclasses may override for testing
     * or to customise the creation pipeline. If initialization fails after
     * {@code createDeepAgent()}, the partially-created agent is destroyed to
     * prevent ResourceMgr entry leaks.</p>
     *
     * @return a fully initialized DeepAgent with skills and business enhancers applied
     */
    protected DeepAgent createAgent() {
        DeepAgent agent = HarnessFactory.createDeepAgent(agentCard, deepAgentConfig, null);
        boolean initialized = false;
        try {
            agent.ensureInitialized();
            EdpaExtHandler.initPerTaskAgent(agent, initResult);
            initialized = true;
        } finally {
            if (!initialized) {
                agent.destroy();
            }
        }
        return agent;
    }

    @Override
    public void destroy(Object agent) {
        if (agent instanceof DeepAgent deepAgent) {
            log.info("EdpAgentFactory destroying DeepAgent, agentId={}", agentCard.getId());
            deepAgent.destroy();
        }
    }
}
