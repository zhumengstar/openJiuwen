/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.edp.config.EdpaToolEventIngress;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.config.SessionStateStore.BackendBinding;
import com.openjiuwen.edp.config.SessionStateStore.CasOutcome;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared parent callback value whose child extra maps are shallow copies.
 *
 * @since 2026-09-08
 */
final class EdpaInvocationEventState {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(EdpaInvocationEventState.class);
    static final String EXTRA_KEY = "edpa.tool_events.invocation";
    static final String SCOPE_KEY = "edpa.tool_events.request_scope";
    static final String CLEANED_CALLS_KEY = "edpa.tool_events.cleaned_calls";
    private static final String CALL_KEY = "edpa.tool_events.attempt";
    private static final String HANDLED_KEY = "edpa.tool_events.handled_attempt";
    private static final String FINISHED_ATTEMPT_KEY = "edpa.tool_events.finished_callback_attempt";

    final LegacyToolCallStateManager manager;
    final String sessionId;
    final String requestId;
    final BackendBinding backend;
    final Set<String> resumeIds;
    final Set<String> calls = ConcurrentHashMap.newKeySet();
    final Map<String, String> failures = new ConcurrentHashMap<>();
    final boolean resumed;
    private volatile boolean delegationPending;

    private EdpaInvocationEventState(SessionStateStore store, String sessionId, String requestId,
            BackendBinding backend, Set<String> resumeIds) {
        manager = new LegacyToolCallStateManager(store);
        this.sessionId = sessionId;
        this.requestId = requestId;
        this.backend = backend;
        this.resumeIds = Set.copyOf(resumeIds);
        resumed = !resumeIds.isEmpty();
        calls.addAll(resumeIds);
    }

    record Attempt(LegacyToolCallStateManager.CallKey key, LegacyToolCallState state, String claimId,
            int callbackAttempt) {
    }

    private record BeginData(String sid, Map<?, ?> scope, Optional<EdpaToolEventIngress> ingress,
            Set<String> interruptedIds, Set<String> results) {
    }

    private record RequestBinding(String requestId, BackendBinding backend) {
    }

    static EdpaInvocationEventState begin(AgentCallbackContext ctx, SessionStateStore store) {
        BeginData data = collectBeginData(ctx);
        RequestBinding request = resolveRequest(ctx, store, data);
        EdpaInvocationEventState invocation = new EdpaInvocationEventState(store, data.sid(),
                request.requestId(), request.backend(), data.results());
        validateWaitingCalls(invocation, data.results());
        ctx.getExtra().put(EXTRA_KEY, invocation);
        return invocation;
    }

    private static BeginData collectBeginData(AgentCallbackContext ctx) {
        String sid = sessionId(ctx);
        Optional<EdpaToolEventIngress> ingress = ingress(ctx);
        Map<?, ?> scope = scope(ctx);
        Set<String> interruptedIds = interruptedIds(ctx);
        Set<String> results = remoteResults(ingress, interruptedIds);
        return new BeginData(sid, scope, ingress, interruptedIds, results);
    }

    private static String sessionId(AgentCallbackContext ctx) {
        String sid = ctx.getSession() == null ? null : ctx.getSession().getSessionId();
        if (sid == null || sid.isBlank()) {
            throw new IllegalStateException("EDPA-TOOL-SESSION-MISSING");
        }
        return sid;
    }

    private static Optional<EdpaToolEventIngress> ingress(AgentCallbackContext ctx) {
        if (ctx.getSession() != null
                && ctx.getSession().getEnvs().get(EdpaToolEventIngress.ENV_KEY) instanceof EdpaToolEventIngress value) {
            return Optional.of(value);
        }
        return Optional.empty();
    }

    private static Map<?, ?> scope(AgentCallbackContext ctx) {
        Object persisted = ctx.getSession().getState(SCOPE_KEY);
        return persisted instanceof Map<?, ?> map ? map : Map.of();
    }

    private static Set<String> interruptedIds(AgentCallbackContext ctx) {
        Set<String> ids = new LinkedHashSet<>();
        if (ctx.getSession().getState(InterruptConstants.INTERRUPTION_KEY) instanceof ToolInterruptionState state
                && state.getInterruptedTools() != null) {
            state.getInterruptedTools().values().forEach(entry -> {
                if (entry == null || entry.getInterruptRequests().values().stream().noneMatch(
                        request -> "a2a_delegate".equals(request.getExtraFields().get("_interrupt_kind")))) {
                    return;
                }
                ToolCall toolCall = ToolCall.class.cast(entry.getToolCall());
                if (toolCall != null && Set.of("call_versatile", "call_subagent").contains(toolCall.getName())) {
                    ids.add(toolCall.getId());
                }
            });
        }
        return ids;
    }

    private static Set<String> remoteResults(Optional<EdpaToolEventIngress> ingress, Set<String> interruptedIds) {
        Set<String> results = new LinkedHashSet<>();
        if (ingress.isPresent() && !interruptedIds.isEmpty()) {
            results.addAll(ingress.orElseThrow().remoteResultCallIds());
            results.retainAll(interruptedIds);
        }
        return results;
    }

    private static RequestBinding resolveRequest(AgentCallbackContext ctx, SessionStateStore store, BeginData data) {
        String taskId = data.ingress().map(EdpaToolEventIngress::taskId).orElse(null);
        if (!data.results().isEmpty()) {
            validateResumeIdentity(data, taskId);
            Object requestIdObj = data.scope().get("logicalRequestId");
            Object backendNameObj = data.scope().get("backendBinding");
            if (!(requestIdObj instanceof String requestId) || !(backendNameObj instanceof String backendName)) {
                throw new IllegalStateException("EDPA-DELEGATE-RESUME-IDENTITY-MISMATCH");
            }
            return new RequestBinding(requestId, BackendBinding.valueOf(backendName));
        }
        if (!data.interruptedIds().isEmpty()) {
            clearClosedDelegateCheckpoint(ctx, store, data.sid(), data.scope(), data.interruptedIds());
        }
        String requestId = taskId == null || taskId.isBlank() ? "edpa-request:" + UUID.randomUUID() : taskId;
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("logicalRequestId", requestId);
        next.put("originTaskId", taskId == null ? "" : taskId);
        BackendBinding backend = store.bindBackend();
        next.put("backendBinding", backend.name());
        ctx.getSession().updateState(Map.of(SCOPE_KEY, Map.copyOf(next)));
        return new RequestBinding(requestId, backend);
    }

    private static void validateResumeIdentity(BeginData data, String taskId) {
        if (!data.interruptedIds().equals(data.results())
                || !(data.scope().get("logicalRequestId") instanceof String)
                || !(data.scope().get("backendBinding") instanceof String)
                || !Objects.equals(data.scope().get("originTaskId"), taskId == null ? "" : taskId)) {
            throw new IllegalStateException("EDPA-DELEGATE-RESUME-IDENTITY-MISMATCH");
        }
    }

    private static void validateWaitingCalls(EdpaInvocationEventState invocation, Set<String> results) {
        for (String id : results) {
            LegacyToolCallState state = invocation.manager.read(invocation.key(id), invocation.backend).orElse(null);
            if (state == null || state.stage() != LegacyToolCallState.Stage.WAIT_DELEGATE) {
                throw new IllegalStateException("EDPA-DELEGATE-NOT-WAITING");
            }
        }
    }

    private static void clearClosedDelegateCheckpoint(AgentCallbackContext ctx, SessionStateStore store, String sid,
            Map<?, ?> scope, Set<String> interruptedIds) {
        if (!(scope.get("logicalRequestId") instanceof String request)
                || !(scope.get("backendBinding") instanceof String binding)) {
            throw new IllegalStateException("EDPA-DELEGATE-RESULT-REQUIRED");
        }
        var manager = new LegacyToolCallStateManager(store);
        for (String id : interruptedIds) {
            var call = manager.read(new LegacyToolCallStateManager.CallKey(sid, request, id),
                    BackendBinding.valueOf(binding)).orElse(null);
            if (call == null && wasCleaned(ctx, request, id)) {
                continue;
            }
            if (call == null || call.stage() != LegacyToolCallState.Stage.CLOSED) {
                throw new IllegalStateException("EDPA-DELEGATE-RESULT-REQUIRED");
            }
        }
        // Clear only a wholly closed delegate checkpoint, never another interaction kind.
        Object rawCheckpoint = ctx.getSession().getState(InterruptConstants.INTERRUPTION_KEY);
        if (!(rawCheckpoint instanceof ToolInterruptionState checkpoint)) {
            throw new IllegalStateException("EDPA-DELEGATE-CHECKPOINT-MISSING");
        }
        if (checkpoint.getInterruptedTools().size() != interruptedIds.size()) {
            throw new IllegalStateException("EDPA-DELEGATE-CHECKPOINT-MIXED");
        }
        Map<String, Object> update = new LinkedHashMap<>();
        update.put(InterruptConstants.INTERRUPTION_KEY, null);
        update.put(CLEANED_CALLS_KEY, null);
        ctx.getSession().updateState(update);
    }

    private static boolean wasCleaned(AgentCallbackContext ctx, String requestId, String callId) {
        Object raw = ctx.getSession().getState(CLEANED_CALLS_KEY);
        if (!(raw instanceof Map<?, ?> marker) || !requestId.equals(marker.get("logicalRequestId"))) {
            return false;
        }
        Object ids = marker.get("toolCallIds");
        return ids instanceof Set<?> values && values.contains(callId);
    }

    static Optional<EdpaInvocationEventState> get(AgentCallbackContext ctx) {
        return Optional.ofNullable(ctx.getExtra().get(EXTRA_KEY))
                .filter(EdpaInvocationEventState.class::isInstance)
                .map(EdpaInvocationEventState.class::cast);
    }

    static boolean blocked(AgentCallbackContext ctx) {
        return Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")) || ctx.hasForceFinishRequest();
    }

    static void markHandled(AgentCallbackContext ctx) {
        ctx.getExtra().put(HANDLED_KEY, ctx.getRetryAttempt());
    }

    static boolean wasHandled(AgentCallbackContext ctx) {
        return Integer.valueOf(ctx.getRetryAttempt()).equals(ctx.getExtra().get(HANDLED_KEY));
    }

    static void claimDelegateResume(AgentCallbackContext ctx, String callId) {
        EdpaInvocationEventState invocation = get(ctx).orElse(null);
        if (invocation == null) {
            return; // Standalone delegate rail hosts retain their existing behavior.
        }
        if (!invocation.resumeIds.contains(callId)) {
            throw new IllegalStateException("EDPA-DELEGATE-RESUME-TARGET-MISMATCH");
        }
        var key = invocation.key(callId);
        var state = invocation.manager.read(key, invocation.backend).orElse(null);
        String claim = UUID.randomUUID().toString();
        var result = invocation.manager.tryResumeDelegate(key, invocation.backend, state, "a2a_delegate", claim);
        if (result.outcome() != CasOutcome.APPLIED) {
            throw new IllegalStateException("EDPA-DELEGATE-RESUME-CLAIM-" + result.outcome());
        }
        ctx.getExtra().put(CALL_KEY, new Attempt(key, result.state(), claim, ctx.getRetryAttempt()));
    }

    boolean open(AgentCallbackContext ctx, ToolCallInputs inputs, String intent, String description, boolean wait) {
        try {
            ToolCall toolCall = ToolCall.class.cast(inputs.getToolCall());
            String callId = toolCall == null ? null : toolCall.getId();
            key(callId);
            // A valid delegate still waits if storage fails; malformed identity cannot create pending work.
            if (wait) {
                delegationPending = true;
            }
            return openAttempt(ctx, inputs, intent, description, wait);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                | NullPointerException error) {
            LOGGER.warn("EDPA-TOOL-EVENT-STATE: start not claimed; tool execution unchanged");
            return false;
        }
    }

    private boolean openAttempt(AgentCallbackContext ctx, ToolCallInputs inputs, String intent, String description,
            boolean wait) {
        Attempt existing = attempt(ctx).orElse(null);
        if (existing != null && existing.callbackAttempt() == ctx.getRetryAttempt()) {
            if (wait && existing.state().stage() == LegacyToolCallState.Stage.OPEN) {
                var transition = manager.markWaitingDelegate(existing.key(), backend, existing.state());
                if (transition.outcome() == CasOutcome.APPLIED) {
                    Attempt refreshed = new Attempt(existing.key(), transition.state(), existing.claimId(),
                            ctx.getRetryAttempt());
                    ctx.getExtra().put(CALL_KEY, refreshed);
                }
            }
            return false;
        }
        ToolCall toolCall = ToolCall.class.cast(inputs.getToolCall());
        String id = toolCall == null ? null : toolCall.getId();
        var key = key(id);
        calls.add(id);
        var expected = manager.read(key, backend).orElse(null);
        // Core resets its counter on delegate resume; persisted attempts still advance monotonically.
        int retry = ctx.getRetryAttempt();
        if (expected != null && expected.stage() == LegacyToolCallState.Stage.CLOSED
                && ctx.getExtra().get(FINISHED_ATTEMPT_KEY) instanceof Integer finished && retry > finished) {
            retry = Math.max(retry, expected.retryAttempt() + 1);
        }
        var request = new LegacyToolCallStateManager.OpenCall()
                .key(key)
                .binding(backend)
                .expected(expected)
                .retry(retry)
                .tool(inputs.getToolName())
                .intent(intent)
                .description(description)
                .waiting(wait);
        var result = manager.tryOpenLegacyCall(request);
        if (result.outcome() == CasOutcome.APPLIED) {
            ctx.getExtra().put(CALL_KEY, new Attempt(key, result.state(), null, ctx.getRetryAttempt()));
        }
        return result.effect() == LegacyToolCallStateManager.Effect.START;
    }

    boolean close(AgentCallbackContext ctx) {
        Attempt attempt = attempt(ctx).orElse(null);
        ctx.getExtra().remove(CALL_KEY);
        if (attempt == null || attempt.callbackAttempt() != ctx.getRetryAttempt()) {
            return false;
        }
        try {
            ctx.getExtra().put(FINISHED_ATTEMPT_KEY, ctx.getRetryAttempt());
            return manager.tryCloseLegacyCall(attempt.key(), backend, attempt.state(), attempt.claimId())
                    .effect() == LegacyToolCallStateManager.Effect.END;
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                | NullPointerException error) {
            LOGGER.warn("EDPA-TOOL-EVENT-STATE: end not claimed; tool result unchanged");
            return false;
        }
    }

    boolean waiting() {
        if (delegationPending) {
            return true;
        }
        try {
            return hasWaitingCall();
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                | NullPointerException error) {
            LOGGER.warn("EDPA-TOOL-EVENT-STATE: unable to read completion; conversation end deferred");
            return true;
        }
    }

    void cleanupClosedCalls(AgentCallbackContext ctx) {
        Set<String> cleaned = new java.util.LinkedHashSet<>();
        for (String call : calls) {
            try {
                LegacyToolCallStateManager.CallKey key = key(call);
                LegacyToolCallState state = manager.read(key, backend).orElse(null);
                if (state != null && state.stage() == LegacyToolCallState.Stage.CLOSED) {
                    CasOutcome outcome = manager.removeClosed(key, backend, state);
                    if (outcome != CasOutcome.APPLIED && outcome != CasOutcome.DUPLICATE) {
                        LOGGER.warn("EDPA-TOOL-EVENT-STATE: closed call cleanup not applied, outcome={}", outcome);
                    } else {
                        cleaned.add(call);
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                    | NullPointerException error) {
                LOGGER.warn("EDPA-TOOL-EVENT-STATE: closed call cleanup failed; request state retained");
            }
        }
        if (!cleaned.isEmpty()) {
            ctx.getSession().updateState(Map.of(CLEANED_CALLS_KEY,
                    Map.of("logicalRequestId", requestId, "toolCallIds", Set.copyOf(cleaned))));
        }
    }

    private boolean hasWaitingCall() {
        for (String call : calls) {
            var state = manager.read(key(call), backend).orElse(null);
            if (state != null && (state.stage() == LegacyToolCallState.Stage.WAIT_DELEGATE
                    || state.stage() == LegacyToolCallState.Stage.RESUMING)) {
                return true;
            }
        }
        return false;
    }

    static Optional<Attempt> attempt(AgentCallbackContext ctx) {
        return Optional.ofNullable(ctx.getExtra().get(CALL_KEY))
                .filter(Attempt.class::isInstance)
                .map(Attempt.class::cast);
    }

    private LegacyToolCallStateManager.CallKey key(String callId) {
        return new LegacyToolCallStateManager.CallKey(sessionId, requestId, callId);
    }
}
