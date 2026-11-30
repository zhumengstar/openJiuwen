/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.task_loop.LoopQueues;

/**
 * Provides the steering queue omitted by the string-input ReActAgent path (agent-core issue #13).
 *
 * <p>In the affected agent-core path, {@code ReActAgent.invoke} only copies {@code loop_queues}
 * from Map input. String input cannot reach that branch, so later {@code pushSteering} calls are
 * silently dropped. This rail binds the public {@link LoopQueues} implementation in
 * {@link #beforeInvoke}, before any after-model or after-tool rail can publish steering.
 *
 * <p>Priority is not the ordering guarantee: callbacks are sorted in descending priority order.
 * The guarantee comes from hook isolation and lifecycle order. The binding is idempotent, so Map
 * input that already carries a queue is left unchanged. This remains a compatibility workaround;
 * automatic queue provisioning belongs in agent-core.
 *
 * @since 2026-08
 */
public final class SteeringProvisionRail extends AgentRail {
    /**
     * Creates the low-priority, idempotent provision rail. Priority carries no ordering guarantee.
     */
    public SteeringProvisionRail() {
        setPriority(1);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!ctx.hasSteeringQueue()) {
            ctx.bindSteeringQueue(new LoopQueues().steering());
        }
    }
}