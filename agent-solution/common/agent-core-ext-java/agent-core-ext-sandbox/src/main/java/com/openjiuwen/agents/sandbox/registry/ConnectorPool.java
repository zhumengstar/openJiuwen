/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.registry;

import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shares one connector per sandbox across the shell, fs and code providers that core creates for it.
 *
 * <p>Connectors are keyed by sandbox type, sandbox identifier, endpoint and connector parameters, created
 * at most once and closed when the JVM shuts down.</p>
 *
 * @since 0.1.3
 */
public final class ConnectorPool {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConnectorPool.class);

    private static final Map<PoolKey, SandboxConnector> CONNECTORS = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(
                OpenJiuwenExecutors.newThread(ConnectorPool::closeAll, "ojw-sandbox-ext-shutdown", false));
    }

    private ConnectorPool() {
    }

    /**
     * Returns the connector of a sandbox, creating it through the registered factory on first use.
     *
     * @param spec configuration view of the sandbox
     * @return shared connector
     */
    public static SandboxConnector acquire(ConnectSpec spec) {
        PoolKey key = new PoolKey(spec.sandboxType(), spec.sandboxId(), spec.baseUrl(), spec.extraParams(),
                spec.authHeaders());
        return CONNECTORS.computeIfAbsent(key,
                ignored -> ConnectorFactoryRegistry.require(spec.sandboxType()).create(spec));
    }

    /**
     * Closes and forgets every pooled connector.
     */
    public static void closeAll() {
        List<SandboxConnector> connectors = new ArrayList<>(CONNECTORS.values());
        CONNECTORS.clear();
        connectors.forEach(ConnectorPool::closeQuietly);
    }

    static void closeType(String sandboxType) {
        List<PoolKey> keys = CONNECTORS.keySet().stream().filter(key -> key.sandboxType().equals(sandboxType))
                .toList();
        for (PoolKey key : keys) {
            SandboxConnector connector = CONNECTORS.remove(key);
            if (connector != null) {
                closeQuietly(connector);
            }
        }
    }

    private static void closeQuietly(SandboxConnector connector) {
        try {
            connector.close();
        } catch (SandboxConnectorException | IllegalStateException | UncheckedIOException ex) {
            LOGGER.warn("Failed to close sandbox connector {}: {}", connector.getClass().getName(), ex.getMessage());
        }
    }

    private record PoolKey(String sandboxType, String sandboxId, String baseUrl, Map<String, Object> extraParams,
            Map<String, String> authHeaders) {
    }
}
