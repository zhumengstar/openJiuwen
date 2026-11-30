/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.registry.ConnectorPool;
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Lazily resolves the pooled connector of the sandbox a provider was created for. Resolution failures surface
 * as failed futures so providers can turn them into error results.
 *
 * @since 0.1.3
 */
final class ConnectorBinding {
    private final ConnectSpec spec;

    private volatile SandboxConnector connector;

    ConnectorBinding(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        this.spec = ConnectSpec.from(endpoint, config);
    }

    <T> CompletableFuture<T> call(Function<SandboxConnector, CompletableFuture<T>> operation) {
        try {
            return operation.apply(connector());
        } catch (SandboxConnectorException | IllegalArgumentException | IllegalStateException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    SandboxConnector connector() {
        SandboxConnector current = connector;
        if (current == null) {
            current = ConnectorPool.acquire(spec);
            connector = current;
        }
        return current;
    }

    boolean has(Capability capability) {
        return connector().capabilities().contains(capability);
    }

    int timeoutSeconds() {
        return spec.timeoutSeconds();
    }

    Map<String, String> interpreters() {
        return spec.optStringMap("interpreters");
    }
}
