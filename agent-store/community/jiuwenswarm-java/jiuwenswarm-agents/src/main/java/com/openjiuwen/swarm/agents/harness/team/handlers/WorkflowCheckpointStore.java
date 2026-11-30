/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowRunState;

import java.util.Map;

/** Persistence boundary for workflow-monitor checkpoints. */
@FunctionalInterface
public interface WorkflowCheckpointStore {
    /** Atomically persist the current run snapshot for a session. */
    void save(String sessionId, Map<String, WorkflowRunState> runs);

    /** Explicit no-persistence policy for callers that only consume live events. */
    static WorkflowCheckpointStore none() {
        return (sessionId, runs) -> { };
    }
}
