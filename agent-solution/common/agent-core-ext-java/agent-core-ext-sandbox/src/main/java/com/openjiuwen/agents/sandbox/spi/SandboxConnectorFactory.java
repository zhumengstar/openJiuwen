/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * Creates connectors for one sandbox type. Implementations are discovered through
 * {@code META-INF/services/com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory} or registered by hand.
 *
 * @since 0.1.3
 */
public interface SandboxConnectorFactory {
    /**
     * Returns the sandbox type served by this factory. Only {@code [a-z0-9-]} is allowed.
     *
     * @return sandbox type, for example {@code my-sandbox}
     */
    String sandboxType();

    /**
     * Validates the configuration before the first connection. Must not perform network calls.
     *
     * @param spec configuration view
     * @throws SandboxConnectorException with {@link SandboxConnectorException.Kind#BAD_REQUEST} when invalid
     */
    default void validate(ConnectSpec spec) {
        // No additional validation by default.
    }

    /**
     * Returns the endpoint reported to core for this sandbox. Must not perform network calls.
     *
     * @param spec configuration view
     * @return endpoint URL, may be empty
     */
    default String baseUrl(ConnectSpec spec) {
        return spec.baseUrl();
    }

    /**
     * Creates the connector. Called once per sandbox type, sandbox identifier and endpoint.
     *
     * @param spec configuration view
     * @return thread-safe connector shared by the shell, fs and code providers of the sandbox
     */
    SandboxConnector create(ConnectSpec spec);
}
