/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.mainplan.a2a.response;

import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.controller.a2a.client.WeightedRandomCandidateSelector;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Optional callback request policy; SDK transport, aggregation and result processing stay in Runtime.
 *
 * @since 0.1.4
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "openjiuwen.demo.remote-response", name = "callback-enabled", havingValue = "true")
public class RemoteCallbackConfiguration {
    private final Environment environment;

    private final ObjectProvider<HostedAgentDefinitions> definitions;

    private final ObjectProvider<HostedRemoteAgentCatalogs> catalogs;

    /**
     * Creates the callback configuration with optional Hosted services.
     *
     * @param environment callback and service properties
     * @param definitions optional Hosted agent definitions
     * @param catalogs optional per-instance remote directories
     */
    public RemoteCallbackConfiguration(Environment environment,
            ObjectProvider<HostedAgentDefinitions> definitions,
            ObjectProvider<HostedRemoteAgentCatalogs> catalogs) {
        this.environment = environment;
        this.definitions = definitions;
        this.catalogs = catalogs;
    }

    @Bean(destroyMethod = "close")
    CallbackCaller remoteCallbackCaller(A2ARemoteAgentCardRegistry registry, A2AProperties properties,
            ObjectProvider<ExternalOutboundSecuritySupport> security,
            ObjectProvider<RemoteTaskResultHook> resultHook) {
        if ("legacy-global".equals(environment.getProperty("openjiuwen.demo.hosted.remote-caller-mode"))) {
            throw new IllegalArgumentException("callback and legacy-global caller modes are mutually exclusive");
        }
        if (!environment.getProperty("openjiuwen.service.a2a.push-notifications", Boolean.class, false)) {
            throw new IllegalArgumentException("callback requires openjiuwen.service.a2a.push-notifications=true");
        }
        String callbackUrl = environment.getRequiredProperty("openjiuwen.demo.remote-response.callback-url");
        URI uri = URI.create(callbackUrl);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || uri.getQuery() != null) {
            throw new IllegalArgumentException("callback-url must be an absolute HTTP(S) callback endpoint");
        }
        String target = environment.getProperty("openjiuwen.demo.remote-response.callback-agent", "");
        String token = environment.getProperty("openjiuwen.demo.remote-response.callback-token", "");
        A2ARemoteAgentClient client = new A2ARemoteAgentClient(registry,
                properties.getRemoteInvocation().getMaxConcurrency(), security.getIfAvailable(),
                new WeightedRandomCandidateSelector(), resultHook.getIfAvailable());
        CallbackOptions options = new CallbackOptions(callbackUrl.replaceAll("/+$", ""), target, token,
                definitions.getIfAvailable() != null);
        return new CallbackCaller(client, client, options, catalogs);
    }

    private record CallbackOptions(String callbackUrl, String target, String token, boolean needsHostedBinding) {
    }

    static final class CallbackCaller implements RemoteAgentCaller, AutoCloseable {
        private final RemoteAgentCaller delegate;
        private final A2ARemoteAgentClient owner;
        private final String callbackUrl;
        private final String target;
        private final String token;
        private final boolean needsHostedBinding;
        private final ObjectProvider<HostedRemoteAgentCatalogs> catalogs;

        CallbackCaller(RemoteAgentCaller delegate, A2ARemoteAgentClient owner, CallbackOptions options,
                ObjectProvider<HostedRemoteAgentCatalogs> catalogs) {
            this.delegate = delegate;
            this.owner = owner;
            this.callbackUrl = options.callbackUrl();
            this.target = options.target();
            this.token = options.token();
            this.needsHostedBinding = options.needsHostedBinding();
            this.catalogs = catalogs;
        }

        @Override
        public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver observer) {
            if (!target.isEmpty() && !target.equals(call.agentName())) {
                return delegate.callOutcome(call, observer);
            }
            if (needsHostedBinding) {
                throw new IllegalStateException("Hosted callbacks require instance-local remote-agents "
                        + "for every calling instance; a global-only catalog cannot identify the callback owner");
            }
            Map<String, Object> metadata = new LinkedHashMap<>(call.metadata());
            metadata.remove("runtime.a2a.callbackToken");
            metadata.put("runtime.a2a.callbackUrl", callbackUrl);
            metadata.put("runtime.a2a.callbackId", "remote-call-" + UUID.randomUUID());
            if (!token.isEmpty()) {
                metadata.put("runtime.a2a.callbackToken", token);
            }
            RemoteCall outbound = new RemoteCall(call.agentName(), call.message(), call.contextId(), call.taskId(),
                    metadata, call.messageMetadata(), call.isCallerStreaming(), call.parts());
            return delegate.callOutcome(outbound, observer);
        }

        @Override
        public RemoteAgentCaller bindCatalog(A2ARemoteAgentCardRegistry catalog) {
            // The default Client's bound view retains its result Hook and shared resources.
            String boundUrl = callbackUrl;
            if (needsHostedBinding) {
                HostedRemoteAgentCatalogs hosted = catalogs.getObject();
                String agentId = hosted.localConfigurations().keySet().stream()
                        .filter(id -> hosted.catalog(id) == catalog).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Cannot identify Hosted callback catalog"));
                boundUrl = callbackUrl + "/" + agentId;
            }
            CallbackOptions options = new CallbackOptions(boundUrl, target, token, false);
            return new CallbackCaller(delegate.bindCatalog(catalog), null, options, catalogs);
        }

        @Override
        public void close() {
            if (owner != null) {
                owner.shutdown();
            }
        }
    }
}
