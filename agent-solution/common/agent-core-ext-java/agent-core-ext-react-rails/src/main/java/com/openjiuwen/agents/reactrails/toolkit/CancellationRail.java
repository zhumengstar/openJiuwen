/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Stops a running agent once its caller has been cancelled.
 *
 * <p>Sub-agents (workflow members, skill sub-agents) run on their own threads; cancelling the calling
 * tool only stops the caller from waiting. Before every model call this rail checks the caller's
 * cancellation flag and, when set, finishes the run without calling the model, so the sub-agent stops at
 * its next step instead of running on until its own timeout.</p>
 *
 * @since 0.1.3
 */
public class CancellationRail extends AgentRail {
    /** Callback priority (higher runs first): checked before any rail that edits the request. */
    public static final int PRIORITY = 99;

    /** Output of a run finished by this rail. */
    public static final String CANCELLED_OUTPUT = "[cancelled] the caller cancelled this run";

    private final BooleanSupplier isCancelled;

    /**
     * Creates the rail.
     *
     * @param isCancelled cancellation flag of the caller
     */
    public CancellationRail(final BooleanSupplier isCancelled) {
        this.isCancelled = Objects.requireNonNull(isCancelled, "isCancelled");
        setPriority(PRIORITY);
    }

    /**
     * Before a model call: a cancelled caller finishes the run instead.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!isCancelled.getAsBoolean()) {
            return;
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("output", CANCELLED_OUTPUT);
        result.put("result_type", "error");
        ctx.requestForceFinish(result);
    }
}
