/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import com.openjiuwen.swarm.common.extensions.AgentServerClientExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.common.extensions.ThirdAgentExtension;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.ThirdAgent;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntime;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntimeAware;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelLifecycleListener;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionEvent;
import com.openjiuwen.swarm.extensions.agentos.auth.AgentOsAuthenticator;
import com.openjiuwen.swarm.extensions.agentos.auth.AuthContext;
import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Combined AgentServerClient and ThirdAgent extension for AgentOS. */
public final class AgentOsRouterExtension
        implements AgentServerClientExtension<AgentServerClient>, ThirdAgentExtension<ThirdAgent>, GatewayRuntimeAware {
    private static final ExtensionMetadata METADATA = new ExtensionMetadata(
            "agentos_router", "AgentOS Router", "0.1.0",
            "Route AgentOS requests through YuanRong and the Agent registry",
            "jiuwenswarm", "0.2.3", Map.of(), Map.of("type", "object"));
    private final AgentOsRouterClient client;
    private final AgentOsThirdAgent thirdAgent;
    private final RouterConfig config;
    private final AgentOsAuthenticator authenticator;
    private volatile GatewayRuntime runtime;
    private final ChannelLifecycleListener lifecycleListener = this::onChannelLifecycle;

    public AgentOsRouterExtension(AgentOsRouterClient client, RouterConfig config) {
        this.client = client;
        this.config = config;
        this.thirdAgent = new AgentOsThirdAgent(client);
        this.authenticator = config.authEnabled()
                ? new AgentOsAuthenticator(config.authServiceUrl(), config.timeoutSeconds()) : null;
    }
    @Override public ExtensionMetadata getMetadata() { return METADATA; }
    @Override public AgentServerClient getClient() { return client; }
    @Override public ThirdAgent getThirdAgent() { return thirdAgent; }
    @Override
    public CompletableFuture<Void> bindGatewayRuntime(GatewayRuntime runtime) {
        this.runtime = runtime;
        client.setRelayBroker(runtime.sshRelayBroker());
        client.setKeyIssuer(runtime.sshKeyIssuer());
        runtime.gatewayServer().addLifecycleListener(lifecycleListener);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> unbindGatewayRuntime() {
        GatewayRuntime current = runtime;
        runtime = null;
        if (current != null) current.gatewayServer().removeLifecycleListener(lifecycleListener);
        client.setRelayBroker(null);
        client.setKeyIssuer(null);
        return CompletableFuture.completedFuture(null);
    }

    CompletableFuture<Void> onChannelLifecycle(ChannelSessionEvent event,
            com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionContext context) {
        if (!"tui".equals(context.channelId())) return CompletableFuture.completedFuture(null);
        if (event == ChannelSessionEvent.DISCONNECTED) {
            client.onTuiDisconnected(context.userId());
            return CompletableFuture.completedFuture(null);
        }
        if (!config.authEnabled()) {
            if (context.userId().isBlank()) {
                context.close(1008, "user identity is required");
                return CompletableFuture.failedFuture(new SecurityException("user identity is required"));
            }
            client.onTuiConnected(context.userId());
            return CompletableFuture.completedFuture(null);
        }
        String token = context.header("authorization");
        if (token.isBlank()) token = context.header("x-token");
        return authenticator.authenticate(new AuthContext("tui", Map.of("token", token),
                context.headers(), context.remoteAddress())).thenCompose(result -> {
                    if (!result.success() || result.userId().isBlank()) {
                        context.close(1008, "authentication failed");
                        return CompletableFuture.failedFuture(new SecurityException("TUI authentication failed"));
                    }
                    context.authenticateAs(result.userId());
                    client.onTuiConnected(result.userId());
                    return CompletableFuture.completedFuture(null);
                });
    }

    @Override
    public CompletableFuture<Void> shutdown() {
        return unbindGatewayRuntime().thenCompose(ignored -> client.shutdown()).whenComplete((ignored, error) -> {
            if (authenticator != null) authenticator.close();
        });
    }
}
