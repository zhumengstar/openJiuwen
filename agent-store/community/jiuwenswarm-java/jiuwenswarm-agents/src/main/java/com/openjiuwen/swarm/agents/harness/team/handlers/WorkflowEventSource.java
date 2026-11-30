/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowProgress;

/** Typed lifecycle and blocking stream used by the Java workflow monitor. */
public interface WorkflowEventSource {
    /** Start accepting and delivering workflow events. */
    void start();

    /** Stop delivery and unblock the iterator. */
    void stop();

    /** Return the blocking event stream; it terminates after {@link #stop()}. */
    Iterable<WorkflowProgress> events();
}
