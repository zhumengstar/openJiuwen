/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Default ThirdAgent implementation when no extension is registered.
 *
 * <p>Mirrors Python's {@code UnsupportedThirdAgent} from
 * {@code jiuwenswarm.gateway.routing.third_agent}. Both methods return an
 * {@code UNSUPPORTED} error.
 *
 * @since 0.2.5
 */
public class UnsupportedThirdAgent implements ThirdAgent {

    private static final UnsupportedThirdAgent INSTANCE = new UnsupportedThirdAgent();

    /**
     * @return the shared singleton (mirrors Python's {@code _UNSUPPORTED_THIRD_AGENT})
     */
    public static UnsupportedThirdAgent getInstance() {
        return INSTANCE;
    }

    private UnsupportedThirdAgent() {
    }

    @Override
    public CompletableFuture<Map<String, Object>> thirdagentList(String userId, String currentAgentType) {
        return CompletableFuture.completedFuture(Map.of(
                "ok", false,
                "error", "3rdagent.list requires an AgentOS Router extension",
                "code", "UNSUPPORTED"));
    }

    @Override
    public CompletableFuture<Map<String, Object>> thirdagentSwitch(
            String userId, String agentType, String sessionId, Map<String, Object> params) {
        return CompletableFuture.completedFuture(Map.of(
                "ok", false,
                "error", "3rdagent.switch requires an AgentOS Router extension",
                "code", "UNSUPPORTED"));
    }
}
