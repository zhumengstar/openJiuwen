/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.routing;

import java.util.Map;

/** Service-provider contract for configurable AgentServer client implementations. */
public interface AgentServerClientProvider {
    String getType();

    AgentServerClient create(Map<String, Object> config);
}
