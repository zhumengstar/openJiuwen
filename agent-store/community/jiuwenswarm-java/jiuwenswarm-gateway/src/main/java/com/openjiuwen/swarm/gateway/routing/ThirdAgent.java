/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Third-party agent directory / switch interface (Gateway domain).
 *
 * <p>Mirrors Python's {@code ThirdAgent(ABC)} from
 * {@code jiuwenswarm.gateway.routing.third_agent}. Provides the {@code 3rdagent.list} and
 * {@code 3rdagent.switch} capability surface for the Gateway; a real implementation is supplied by
 * an AgentOS Router extension, otherwise {@link UnsupportedThirdAgent} is used.
 *
 * @since 0.2.5
 */
public interface ThirdAgent {

    /**
     * Normalize an agent_type value; default accepts any non-empty value.
     *
     * <p>Mirrors Python's default concrete implementation on the ABC.
     *
     * @param raw raw agent_type
     * @return normalized agent_type (defaults to {@code "jiuwenswarm"})
     * @since 0.2.5
     */
    default String normalizeAgentType(Object raw) {
        String agentType = raw != null ? raw.toString().strip().toLowerCase() : "";
        return agentType.isEmpty() ? "jiuwenswarm" : agentType;
    }

    /**
     * Handle {@code 3rdagent.list} for a user.
     *
     * @param userId            user id
     * @param currentAgentType current agent type (optional, may be empty)
     * @return result dict
     * @since 0.2.5
     */
    CompletableFuture<Map<String, Object>> thirdagentList(String userId, String currentAgentType);

    /**
     * Handle {@code 3rdagent.switch} for (user_id, agent_type).
     *
     * @param userId    user id
     * @param agentType agent type to switch to
     * @param sessionId session id (optional, may be empty)
     * @param params    extra params (nullable)
     * @return result dict
     * @since 0.2.5
     */
    CompletableFuture<Map<String, Object>> thirdagentSwitch(
            String userId, String agentType, String sessionId, Map<String, Object> params);
}
