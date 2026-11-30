/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import java.util.EnumSet;
import java.util.Set;

/**
 * Enforced lifecycle states for one managed agent runtime.
 *
 * @since 0.2.5
 */
public enum AgentLifecycleState {
    NEW,
    STARTING,
    READY,
    LEASED,
    DRAINING,
    FAILED,
    CLOSED;

    /** Return whether this state may transition to {@code target}. */
    public boolean canTransitionTo(AgentLifecycleState target) {
        return allowedTargets(this).contains(target);
    }

    /** Validate and return the target state. */
    public AgentLifecycleState transitionTo(AgentLifecycleState target) {
        if (target == this || canTransitionTo(target)) {
            return target;
        }
        throw new IllegalStateException("Illegal agent lifecycle transition: " + this + " -> " + target);
    }

    private static Set<AgentLifecycleState> allowedTargets(AgentLifecycleState source) {
        return switch (source) {
            case NEW -> EnumSet.of(STARTING, DRAINING, CLOSED);
            case STARTING -> EnumSet.of(READY, FAILED, DRAINING);
            case READY -> EnumSet.of(LEASED, DRAINING, FAILED);
            case LEASED -> EnumSet.of(READY, DRAINING, FAILED);
            case DRAINING -> EnumSet.of(FAILED, CLOSED);
            case FAILED -> EnumSet.of(DRAINING, CLOSED);
            case CLOSED -> EnumSet.noneOf(AgentLifecycleState.class);
        };
    }
}
