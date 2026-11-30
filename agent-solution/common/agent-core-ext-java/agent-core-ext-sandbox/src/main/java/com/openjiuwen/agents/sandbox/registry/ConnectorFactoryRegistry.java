/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.registry;

import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lookup of registered connector factories by sandbox type. Populated by {@link ExternalSandboxes}.
 *
 * @since 0.1.3
 */
public final class ConnectorFactoryRegistry {
    private static final Map<String, SandboxConnectorFactory> FACTORIES = new ConcurrentHashMap<>();

    private ConnectorFactoryRegistry() {
    }

    /**
     * Finds the factory of a sandbox type.
     *
     * @param sandboxType sandbox type
     * @return factory when registered
     */
    public static Optional<SandboxConnectorFactory> find(String sandboxType) {
        return sandboxType == null ? Optional.empty() : Optional.ofNullable(FACTORIES.get(sandboxType));
    }

    /**
     * Returns the factory of a sandbox type.
     *
     * @param sandboxType sandbox type
     * @return registered factory
     * @throws SandboxConnectorException with {@link SandboxConnectorException.Kind#BAD_REQUEST} when unknown
     */
    public static SandboxConnectorFactory require(String sandboxType) {
        return find(sandboxType).orElseThrow(() -> new SandboxConnectorException(
                SandboxConnectorException.Kind.BAD_REQUEST,
                "no connector registered for sandbox_type '" + sandboxType
                        + "'; call ExternalSandboxes.registerAll() at application start"));
    }

    /**
     * Returns the registered sandbox types.
     *
     * @return immutable snapshot
     */
    public static Set<String> types() {
        return Set.copyOf(FACTORIES.keySet());
    }

    static void put(SandboxConnectorFactory factory) {
        FACTORIES.put(factory.sandboxType(), factory);
    }

    static void remove(String sandboxType) {
        FACTORIES.remove(sandboxType);
    }
}
