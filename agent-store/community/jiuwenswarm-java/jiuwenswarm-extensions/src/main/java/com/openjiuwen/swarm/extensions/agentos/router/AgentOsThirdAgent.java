/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import com.openjiuwen.swarm.extensions.agentos.runtime.AgentRuntime;
import com.openjiuwen.swarm.gateway.routing.ThirdAgent;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Gateway-facing third-party AgentOS list/switch adapter. */
public final class AgentOsThirdAgent implements ThirdAgent {
    private final AgentOsRouterClient router;
    public AgentOsThirdAgent(AgentOsRouterClient router) { this.router = router; }
    @Override public String normalizeAgentType(Object raw) { return AgentRuntime.normalizeAgentType(raw); }
    @Override public CompletableFuture<Map<String, Object>> thirdagentList(String userId, String currentAgentType) {
        return router.thirdAgentList(userId, currentAgentType);
    }
    @Override public CompletableFuture<Map<String, Object>> thirdagentSwitch(
            String userId, String agentType, String sessionId, Map<String, Object> params) {
        return router.thirdAgentSwitch(userId, agentType, sessionId);
    }
}
