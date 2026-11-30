/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import static com.openjiuwen.edp.rail.LegacyToolCallState.Stage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.config.SessionStateStore.BackendBinding;
import com.openjiuwen.edp.config.SessionStateStore.CasOutcome;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Claims effects before stream writes and does not promise transactional stream delivery.
 *
 * @since 2026-09-08
 */
final class LegacyToolCallStateManager {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SessionStateStore store;

    LegacyToolCallStateManager(SessionStateStore store) {
        this.store = store;
    }

    record CallKey(String sessionId, String logicalRequestId, String toolCallId) {
        CallKey {
            if (sessionId == null || sessionId.isBlank() || logicalRequestId == null || logicalRequestId.isBlank()
                    || toolCallId == null || toolCallId.isBlank()) {
                throw new IllegalArgumentException("EDPA-TOOL-CALL-IDENTITY-MISSING");
            }
        }

        String field() {
            return "edpa.tool_events.call:" + encode(List.of(logicalRequestId, toolCallId));
        }
    }

    enum Effect {
        NONE, START, RESUME, END
    }

    record Transition(CasOutcome outcome, LegacyToolCallState state, Effect effect) {
    }

    static final class OpenCall {
        private CallKey key;
        private BackendBinding binding;
        private LegacyToolCallState expected;
        private int retry;
        private String tool;
        private String intent;
        private String description;
        private boolean waiting;

        OpenCall key(CallKey value) {
            key = value;
            return this;
        }

        OpenCall binding(BackendBinding value) {
            binding = value;
            return this;
        }

        OpenCall expected(LegacyToolCallState value) {
            expected = value;
            return this;
        }

        OpenCall retry(int value) {
            retry = value;
            return this;
        }

        OpenCall tool(String value) {
            tool = value;
            return this;
        }

        OpenCall intent(String value) {
            intent = value;
            return this;
        }

        OpenCall description(String value) {
            description = value;
            return this;
        }

        OpenCall waiting(boolean value) {
            waiting = value;
            return this;
        }
    }

    Optional<LegacyToolCallState> read(CallKey key, BackendBinding binding) {
        var read = store.readPinned(key.sessionId(), key.field(), binding);
        if (!read.available()) {
            throw new IllegalStateException("EDPA-TOOL-STATE-UNAVAILABLE");
        }
        if (read.value() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(read.value(), LegacyToolCallState.class));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("EDPA-TOOL-STATE-INVALID", error);
        }
    }

    Transition tryOpenLegacyCall(OpenCall request) {
        if (request.expected != null
                && (request.expected.stage() != Stage.CLOSED || request.retry <= request.expected.retryAttempt())) {
            return conflict(request.expected);
        }
        LegacyToolCallState next = new LegacyToolCallState(UUID.randomUUID().toString(), request.retry,
                request.expected == null ? 1 : request.expected.revision() + 1,
                request.waiting ? Stage.WAIT_DELEGATE : Stage.OPEN, UUID.randomUUID().toString(), null, request.tool,
                request.intent, request.description);
        return commit(request.key, request.binding, request.expected, next, Effect.START);
    }

    Transition markWaitingDelegate(CallKey key, BackendBinding binding, LegacyToolCallState expected) {
        if (expected == null || expected.stage() != Stage.OPEN) {
            return conflict(expected);
        }
        return commit(key, binding, expected, advance(expected, Stage.WAIT_DELEGATE, null), Effect.NONE);
    }

    Transition tryResumeDelegate(CallKey key, BackendBinding binding, LegacyToolCallState expected, String kind,
            String claimId) {
        if (expected == null || expected.stage() != Stage.WAIT_DELEGATE || !"a2a_delegate".equals(kind)
                || claimId == null || claimId.isBlank()) {
            return conflict(expected);
        }
        return commit(key, binding, expected, advance(expected, Stage.RESUMING, claimId), Effect.RESUME);
    }

    Transition tryCloseLegacyCall(CallKey key, BackendBinding binding, LegacyToolCallState expected, String claimId) {
        if (expected == null || (expected.stage() != Stage.OPEN && expected.stage() != Stage.RESUMING)
                || (expected.stage() == Stage.RESUMING && !Objects.equals(expected.resumeClaimId(), claimId))) {
            return conflict(expected);
        }
        return commit(key, binding, expected, advance(expected, Stage.CLOSED, expected.resumeClaimId()), Effect.END);
    }

    CasOutcome removeClosed(CallKey key, BackendBinding binding, LegacyToolCallState expected) {
        if (expected == null || expected.stage() != Stage.CLOSED) {
            return CasOutcome.CONFLICT;
        }
        return store.removePinnedIfEquals(key.sessionId(), key.field(), binding, json(expected));
    }

    private LegacyToolCallState advance(LegacyToolCallState state, Stage next, String claim) {
        return new LegacyToolCallState(state.attemptId(), state.retryAttempt(), state.revision() + 1, next,
                state.attemptId() + ":" + (state.revision() + 1) + ":" + next + ":" + claim, claim, state.toolName(),
                state.queryIntent(), state.queryDescription());
    }

    private Transition commit(CallKey key, BackendBinding binding, LegacyToolCallState expected,
            LegacyToolCallState next, Effect effect) {
        CasOutcome outcome = store.compareAndSetPinned(key.sessionId(), key.field(), binding,
                expected == null ? null : json(expected), json(next));
        return new Transition(outcome, next, outcome == CasOutcome.APPLIED ? effect : Effect.NONE);
    }

    private static Transition conflict(LegacyToolCallState state) {
        return new Transition(CasOutcome.CONFLICT, state, Effect.NONE);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("EDPA-TOOL-STATE-INVALID", error);
        }
    }

    private static String encode(Object value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json(value).getBytes(StandardCharsets.UTF_8));
    }
}
