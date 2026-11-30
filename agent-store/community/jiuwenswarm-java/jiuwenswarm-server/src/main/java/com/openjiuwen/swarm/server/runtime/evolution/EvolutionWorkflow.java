/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Immutable durable state for one skill-evolution proposal. */
public record EvolutionWorkflow(String id, String sessionId, String skillName, String action,
                                String userIntent, EvolutionWorkflowState state, long revision,
                                String requestTokenHash, Map<String, Object> proposal,
                                Map<String, Object> result, String error,
                                Instant createdAt, Instant updatedAt) {
    public EvolutionWorkflow {
        id = required(id, "id");
        sessionId = required(sessionId, "sessionId");
        skillName = required(skillName, "skillName");
        action = required(action, "action");
        userIntent = text(userIntent);
        state = state == null ? EvolutionWorkflowState.PROPOSED : state;
        requestTokenHash = required(requestTokenHash, "requestTokenHash");
        proposal = immutable(proposal);
        result = immutable(result);
        error = text(error);
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    /** Return the next revision with a changed state and payload. */
    public EvolutionWorkflow transition(EvolutionWorkflowState next, Map<String, Object> nextResult,
                                        String nextError, Instant now) {
        return new EvolutionWorkflow(id, sessionId, skillName, action, userIntent, next,
                revision + 1, requestTokenHash, proposal, nextResult, nextError, createdAt, now);
    }

    /** Serialize without exposing the original idempotency token. */
    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schema_version", 1);
        value.put("id", id);
        value.put("session_id", sessionId);
        value.put("skill_name", skillName);
        value.put("action", action);
        value.put("user_intent", userIntent);
        value.put("state", state.name().toLowerCase());
        value.put("revision", revision);
        value.put("request_token_hash", requestTokenHash);
        value.put("proposal", proposal);
        value.put("result", result);
        value.put("error", error);
        value.put("created_at", createdAt.toString());
        value.put("updated_at", updatedAt.toString());
        return value;
    }

    /** Serialize the client-visible state without the idempotency-token hash. */
    public Map<String, Object> toPublicMap() {
        Map<String, Object> value = new LinkedHashMap<>(toMap());
        value.remove("request_token_hash");
        return Collections.unmodifiableMap(value);
    }

    /** Deserialize one persisted workflow. */
    public static EvolutionWorkflow fromMap(Map<String, Object> value) {
        return new EvolutionWorkflow(text(value.get("id")), text(value.get("session_id")),
                text(value.get("skill_name")), text(value.get("action")), text(value.get("user_intent")),
                EvolutionWorkflowState.valueOf(text(value.get("state")).toUpperCase()),
                number(value.get("revision")), text(value.get("request_token_hash")),
                map(value.get("proposal")), map(value.get("result")), text(value.get("error")),
                Instant.parse(text(value.get("created_at"))), Instant.parse(text(value.get("updated_at"))));
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.strip();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(text(value));
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, item) -> copy.put(String.valueOf(key), item));
        return copy;
    }

    private static Map<String, Object> immutable(Map<String, Object> value) {
        return value == null || value.isEmpty() ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }
}
