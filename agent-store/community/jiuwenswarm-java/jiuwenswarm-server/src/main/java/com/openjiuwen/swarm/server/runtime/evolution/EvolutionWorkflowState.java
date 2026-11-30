/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

/** Legal durable states of an evolution workflow. */
public enum EvolutionWorkflowState {
    PROPOSED,
    APPROVED,
    REJECTED,
    APPLYING,
    APPLIED,
    FAILED
}
