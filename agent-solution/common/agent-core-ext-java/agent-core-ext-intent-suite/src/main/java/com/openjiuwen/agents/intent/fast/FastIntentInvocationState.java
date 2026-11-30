/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * One Runner invocation's state. Caller rehydrates continuation evidence on trusted resumes.
 *
 * @since 0.1.1
 */
public final class FastIntentInvocationState {
    /**
     * Run-context key for the current fast-intent invocation state.
     */
    public static final String KEY = "fastIntent.invocationState";

    /**
     * Session-state key for fast-intent continuation evidence.
     */
    public static final String CHECKPOINT_KEY = "fastIntent.checkpoint";

    private final String currentUserQuery;
    private final Set<String> handledControlKeys;
    private final Set<String> selectedIntents;
    private FastIntentInvocationKind kind;
    private boolean isAttempted;
    private boolean isQueryRestored;
    private String toolCallId;
    private int reclassifications;
    private String controlKey;
    private String controlPayload;

    public FastIntentInvocationState(FastIntentInvocationKind kind, String currentUserQuery,
            FastIntentCheckpoint checkpoint) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.currentUserQuery = Objects.requireNonNull(currentUserQuery, "currentUserQuery");
        Objects.requireNonNull(checkpoint, "checkpoint");
        toolCallId = checkpoint.toolCallId();
        reclassifications = checkpoint.reclassifications();
        handledControlKeys = new LinkedHashSet<>(checkpoint.handledControlKeys());
        selectedIntents = new LinkedHashSet<>(checkpoint.selectedIntents());
    }

    /**
     * Creates routing state for a new user request without continuation evidence.
     *
     * @param query current user business input
     * @return new invocation state without continuation evidence
     */
    public static FastIntentInvocationState newRequest(String query) {
        return new FastIntentInvocationState(FastIntentInvocationKind.NEW_REQUEST, query, FastIntentCheckpoint.empty());
    }

    /**
     * Returns the invocation state stored in the callback run context.
     *
     * @param context current callback context containing invocation state
     * @return stored invocation state, or an empty value when no fast-intent state is present
     */
    public static Optional<FastIntentInvocationState> from(AgentCallbackContext context) {
        Object run = context.getExtra().get("run_context");
        return run instanceof Map<?, ?> map && map.get(KEY) instanceof FastIntentInvocationState state
                ? Optional.of(state)
                : Optional.empty();
    }

    public String currentUserQuery() {
        return currentUserQuery;
    }

    public synchronized FastIntentInvocationKind kind() {
        return kind;
    }

    public synchronized String toolCallId() {
        return toolCallId;
    }

    /**
     * Claims the single routing attempt allowed for a new or reclassified invocation.
     *
     * @return true only when this call claims the routing attempt
     */
    public synchronized boolean beginAttempt() {
        if (isAttempted || (kind != FastIntentInvocationKind.NEW_REQUEST
                && kind != FastIntentInvocationKind.TRUSTED_RECLASSIFICATION)) {
            return false;
        }
        isAttempted = true;
        return true;
    }

    /**
     * Claims the one-time restoration of user input during trusted reclassification.
     *
     * @return true only when this call claims user-input restoration
     */
    public synchronized boolean restoreQueryOnce() {
        if (kind != FastIntentInvocationKind.TRUSTED_RECLASSIFICATION || isQueryRestored) {
            return false;
        }
        isQueryRestored = true;
        return true;
    }

    synchronized void register(String id, String intentId) {
        if (kind == FastIntentInvocationKind.TRUSTED_RECLASSIFICATION && selectedIntents.contains(intentId)) {
            throw new IllegalStateException("FAST_INTENT_REPEATED_TARGET");
        }
        toolCallId = id;
        selectedIntents.add(intentId);
    }

    /**
     * Called only by a trusted protocol adapter after matching the original pending ToolCall.
     *
     * @param id original pending tool-call identifier
     * @param key deduplication key for the trusted control result
     * @param normalizedPayload normalized control payload from the trusted protocol adapter
     */
    public synchronized void expectControl(String id, String key, String normalizedPayload) {
        if (kind != FastIntentInvocationKind.REMOTE_RESULT_RESUME || !owns(id) || key == null || key.isBlank()
                || normalizedPayload == null) {
            throw new IllegalArgumentException("FAST_INTENT_CONTROL_CORRELATION_INVALID");
        }
        controlKey = key;
        controlPayload = normalizedPayload;
    }

    synchronized boolean isControl(Object payload) {
        return controlKey != null && Objects.equals(controlPayload, payload);
    }

    synchronized void reclassify() {
        if (controlKey == null || !handledControlKeys.add(controlKey) || reclassifications >= 1) {
            throw new IllegalStateException("FAST_INTENT_RECLASSIFICATION_LIMIT");
        }
        reclassifications++;
        kind = FastIntentInvocationKind.TRUSTED_RECLASSIFICATION;
        isAttempted = false;
        isQueryRestored = false;
        controlKey = null;
        controlPayload = null;
        toolCallId = "";
    }

    /**
     * Checks whether the supplied tool-call ID belongs to this invocation.
     *
     * @param id original pending tool-call identifier
     * @return true if the ID matches the active tool call
     */
    public synchronized boolean owns(String id) {
        return id != null && !id.isBlank() && id.equals(toolCallId);
    }

    /**
     * Snapshots tool ownership and reclassification history for the next invocation.
     *
     * @return immutable continuation evidence for the next invocation
     */
    public synchronized FastIntentCheckpoint checkpoint() {
        return new FastIntentCheckpoint(toolCallId, reclassifications, handledControlKeys, selectedIntents);
    }

    synchronized void completed() {
        toolCallId = "";
    }

    @Override
    public String toString() {
        return "FastIntentInvocationState[" + kind() + "]";
    }
}
