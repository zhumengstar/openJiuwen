/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

import com.openjiuwen.swarm.common.extensions.AgentServerClientExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Built-in extension exposing the YuanRong frontend client. */
public final class YuanrongAgentServerClientExtension implements AgentServerClientExtension<AgentServerClient> {
    private static final ExtensionMetadata METADATA = new ExtensionMetadata(
            "agent_client", "AgentServer Client", "0.1.0",
            "Provide AgentServerClient implementation via extension", "jiuwenswarm",
            "0.1.0", Map.of(), Map.of("type", "object"));

    private final YuanrongFrontendAgentClient client;

    public YuanrongAgentServerClientExtension(YuanrongFrontendAgentClient client) {
        this.client = client;
    }

    @Override
    public ExtensionMetadata getMetadata() {
        return METADATA;
    }

    @Override
    public AgentServerClient getClient() {
        return client;
    }

    public YuanrongFrontendAgentClient getYuanrongClient() {
        return client;
    }

    @Override
    public CompletableFuture<Void> shutdown() {
        client.close();
        return CompletableFuture.completedFuture(null);
    }
}
