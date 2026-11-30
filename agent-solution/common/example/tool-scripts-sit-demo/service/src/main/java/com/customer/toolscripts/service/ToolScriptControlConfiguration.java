/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.service;

import com.customer.toolscripts.agent.ToolScriptControlRail;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.edp.handler.EdpAgentFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.spec.spi.AgentHandler;

import jakarta.annotation.PostConstruct;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 宿主侧装配：把 SIT 控制 Rail 挂到 EDPA handler 与其 DeepAgent 配置上。
 *
 * <p>属 runtime 服务层职责；语义层的 Tool/Rail 实现位于 fixture-core 的 agent 包。
 *
 * @since 2026-09-28
 */
@Configuration
public class ToolScriptControlConfiguration {
    private final AgentHandler agentHandler;
    private final EdpaExtHandler.InitResult initResult;

    public ToolScriptControlConfiguration(AgentHandler agentHandler, EdpaExtHandler.InitResult initResult) {
        this.agentHandler = agentHandler;
        this.initResult = initResult;
    }

    /**
     * Registers the SIT control rail on the EDPA deep-agent handler and its configuration.
     */
    @PostConstruct
    public void registerControlRail() {
        if (!(agentHandler instanceof EdpaExtHandler handler) || handler.getDeepAgent() == null) {
            throw new IllegalStateException("TSCRIPT_EDPA_HANDLER_NOT_READY");
        }
        DeepAgentConfig config = initResult.getDeepAgentConfig();
        if (config == null) {
            throw new IllegalStateException("TSCRIPT_EDPA_CONFIG_NOT_READY");
        }
        config.getRails().add(new ToolScriptControlRail());
        handler.getDeepAgent().getAgent().registerRail(new ToolScriptControlRail());
    }

    /**
     * Exposes the EDPA agent factory used by the fixture host.
     *
     * @return agent factory backed by the EDPA extension handler
     */
    @Bean
    AgentFactory toolScriptAgentFactory() {
        return new EdpAgentFactory(initResult);
    }
}
