/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.config;

/**
 * Group settings (L2 §4.9), mirroring Python {@code multi_agent/agent_group/config.py:GroupSettings}:
 * {@code max_concurrent_agents = 5}, {@code timeout = 300} seconds.
 *
 * @since 0.1.1
 */
public final class GroupSettings {
    private final int maxConcurrentAgents;
    private final int timeout;

    private GroupSettings(int maxConcurrentAgents, int timeout) {
        this.maxConcurrentAgents = maxConcurrentAgents;
        this.timeout = timeout;
    }

    /**
     * Default settings — 5 concurrent agents, 300s timeout (Python defaults).
     *
     * @return default group settings
     * @since 0.1.1
     */
    public static GroupSettings defaults() {
        return new GroupSettings(5, 300);
    }

    /**
     * Python {@code GroupSettings(max_concurrent_agents, timeout)} parity.
     *
     * @param maxConcurrentAgents concurrent upper bound
     * @param timeout timeout seconds
     * @return group settings
     * @since 0.1.1
     */
    public static GroupSettings of(int maxConcurrentAgents, int timeout) {
        return new GroupSettings(maxConcurrentAgents, timeout);
    }

    /**
     * Python {@code max_concurrent_agents} parity; derived into {@code TeamConfig.maxConcurrentMessages}.
     *
     * @return concurrent upper bound
     * @since 0.1.1
     */
    public int getMaxConcurrentAgents() {
        return maxConcurrentAgents;
    }

    /**
     * Python {@code timeout} parity (seconds); derived into {@code TeamConfig.messageTimeout}.
     *
     * @return timeout seconds
     * @since 0.1.1
     */
    public int getTimeout() {
        return timeout;
    }
}
