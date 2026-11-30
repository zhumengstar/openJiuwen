/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionProvider;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.extensions.agentos.config.AgentOsConfigLoader;
import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;
import com.openjiuwen.swarm.extensions.agentos.registry.RegistryClient;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentManager;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongFrontendAgentClient;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.AgentServerClientProvider;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** ServiceLoader provider for {@code gateway.agent_client.type=agentos_router}. */
public final class AgentOsExtensionProvider implements ExtensionProvider, AgentServerClientProvider {
    @Override public String getType() { return "agentos_router"; }

    @Override
    public AgentServerClient create(Map<String, Object> agentClientConfig) {
        Map<String, Object> root = Map.of(
                "gateway", Map.of(
                        "agent_client", agentClientConfig,
                        "agentos", agentClientConfig.getOrDefault("agentos", Map.of())),
                "channels", agentClientConfig.getOrDefault("channels", Map.of()));
        return createClient(AgentOsConfigLoader.load(root));
    }

    @Override
    public Collection<? extends BaseExtension> createExtensions(ExtensionRegistry registry) {
        Map<String, Object> config = registry.getConfig().config();
        if (!AgentOsConfigLoader.isSelected(config)) return List.of();
        RouterConfig routerConfig = AgentOsConfigLoader.load(config);
        return List.of(new AgentOsRouterExtension(createClient(routerConfig), routerConfig));
    }

    private static AgentOsRouterClient createClient(RouterConfig config) {
        YuanrongFrontendAgentClient yuanrong = new YuanrongFrontendAgentClient(
                config.frontendEndpoint(), config.functionVersionUrn(), config.concurrency(),
                config.invokeTimeoutSeconds(), config.agentTimeoutSeconds(), config.agentNamespace(), 900);
        AgentOsRouterClient router = new AgentOsRouterClient(config, yuanrong,
                new RegistryClient(config.registry()),
                new AgentManager(config.creatingTimeoutSeconds(), config.agentKeyFields()));
        return router;
    }
}
