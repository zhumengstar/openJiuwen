/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.extension;

/**
 * Customizes a Core agent before it is made available for execution.
 *
 * <p>Declare implementations as Spring beans; {@code Ordered/@Order} determines their
 * invocation order. Each actual instance is customized once. Task instances of the same
 * business agent receive the same logical ID, but distinct objects. Implementations may
 * run concurrently for different instances and must create instance-specific rails inside
 * the callback. Request-dependent behavior belongs in rail callbacks.
 *
 * <p>This extension does not transfer ownership of the agent or its resources.
 *
 * @since 0.1.2
 */
@FunctionalInterface
public interface AgentInstanceCustomizer {
    /**
     * Configures host-owned execution channels before skill metadata fallback and DeepAgent initialization.
     * Existing implementations remain compatible; skill and rail installation belongs in {@link #customize}.
     *
     * @param agentId stable business ID supplied by the Runtime
     * @param actualAgent a BaseAgent or a not-yet-initialized DeepAgent
     */
    default void configureHost(String agentId, Object actualAgent) {
    }

    /**
     * Adds capabilities using the agent's public Core APIs.
     *
     * @param agentId stable business ID supplied by the Runtime, not a task or Core card ID
     * @param actualAgent a BaseAgent or an initialized DeepAgent; never an ID string
     * @throws RuntimeException if initialization must fail; the instance will not execute
     */
    void customize(String agentId, Object actualAgent);
}
