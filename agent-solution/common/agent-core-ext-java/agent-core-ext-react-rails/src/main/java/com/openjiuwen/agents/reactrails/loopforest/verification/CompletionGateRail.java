/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.verification;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Converts a successful verifier result into a one-shot instruction to deliver the final artifact.
 *
 * <p>The verifier tool name and boolean success field are configuration, not task knowledge. This
 * lets a host reuse the convergence mechanism with its own deterministic verifier while retaining
 * the loop-forest rule that completion is established by code rather than model intent.
 *
 * @since 2026-09
 */
public final class CompletionGateRail extends AgentRail {
    private final String verifierToolName;
    private final String successResultKey;
    private final String artifactPath;
    private final AtomicBoolean fired = new AtomicBoolean();
    private final AtomicInteger injections = new AtomicInteger();

    /**
     * Creates a completion gate.
     *
     * @param verifierToolName verifier tool id
     * @param successResultKey boolean result field that signals success
     * @param artifactPath     final artifact path shown to the model
     */
    public CompletionGateRail(String verifierToolName, String successResultKey, String artifactPath) {
        this.verifierToolName = requireText(verifierToolName, "verifierToolName");
        this.successResultKey = requireText(successResultKey, "successResultKey");
        this.artifactPath = requireText(artifactPath, "artifactPath");
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        fired.set(false);
        injections.set(0);
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (fired.get() || !(ctx.getInputs() instanceof ToolCallInputs inputs)
                || !verifierToolName.equals(inputs.getToolName())) {
            return;
        }
        if (isVerificationPassed(inputs.getToolResult()) && fired.compareAndSet(false, true)) {
            injections.incrementAndGet();
            ctx.pushSteering(completionMessage());
        }
    }

    private boolean isVerificationPassed(Object result) {
        return result instanceof Map<?, ?> values
                && Boolean.TRUE.equals(values.get(successResultKey));
    }

    private String completionMessage() {
        return "VERIFICATION PASSED. Write the final artifact now (" + artifactPath
                + ") using the verified result, then end with DONE. Do not call "
                + verifierToolName + " again.";
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * Reports whether this run has observed verifier success.
     *
     * @return true after the first successful verifier result in the current run
     */
    public boolean fired() {
        return fired.get();
    }

    /**
     * Returns the number of completion instructions injected in the current run.
     *
     * @return zero or one
     */
    public int injections() {
        return injections.get();
    }
}