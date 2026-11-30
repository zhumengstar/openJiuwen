/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.runtime;

import java.util.Collections;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Transport-neutral lifecycle contract for local and remote team members. */
public interface TeamMemberTransport {
    /** Begin or resume one member turn. The returned future must be cancelable. */
    CompletableFuture<Outcome> invoke(Request request, EventSink events);

    /** Transport identity such as {@code local} or {@code a2a}. */
    String type();

    /** Immutable invocation coordinates. */
    record Request(String sessionId, String tenantId, String teamId, String parentTaskId, String memberId,
            String requestId, String streamId, String prompt, String remoteAgentName, String remoteContextId,
            String remoteTaskId, Set<String> requiredCapabilities, TeamPermissionScope permissions,
            Map<String, Object> metadata) {
        public Request {
            sessionId = required(sessionId, "sessionId");
            tenantId = required(tenantId, "tenantId");
            teamId = required(teamId, "teamId");
            parentTaskId = required(parentTaskId, "parentTaskId");
            memberId = required(memberId, "memberId");
            requestId = required(requestId, "requestId");
            streamId = required(streamId, "streamId");
            prompt = prompt == null ? "" : prompt;
            remoteAgentName = remoteAgentName == null ? "" : remoteAgentName.strip();
            remoteContextId = remoteContextId == null ? "" : remoteContextId.strip();
            remoteTaskId = remoteTaskId == null ? "" : remoteTaskId.strip();
            requiredCapabilities = requiredCapabilities == null ? Set.of() : Set.copyOf(requiredCapabilities);
            permissions = permissions == null ? TeamPermissionScope.denyAll() : permissions;
            metadata = sanitizedMetadata(metadata);
        }
    }

    /** One transport event before coordinator identity/sequence wrapping. */
    record TransportEvent(String type, Map<String, Object> payload) {
        public TransportEvent {
            type = required(type, "type");
            payload = sanitizedMetadata(payload);
        }
    }

    /** Terminal member result. */
    record Outcome(String state, String result, String remoteTaskId, String errorCode, String errorMessage) {
        public Outcome {
            state = required(state, "state");
            result = result == null ? "" : result;
            remoteTaskId = remoteTaskId == null ? "" : remoteTaskId;
            errorCode = errorCode == null ? "" : errorCode;
            errorMessage = errorMessage == null ? "" : errorMessage;
        }

        public static Outcome failed(String code, String message, String remoteTaskId) {
            return new Outcome("failed", "", remoteTaskId, code, message);
        }
    }

    @FunctionalInterface
    interface EventSink {
        /** Synchronous delivery is intentional and supplies transport backpressure. */
        void emit(TransportEvent event);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.strip();
    }

    private static Map<String, Object> sanitizedMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            String normalized = key == null ? "" : key.toLowerCase(java.util.Locale.ROOT);
            if (!normalized.matches(".*(secret|token|password|api[_-]?key|authorization).*")) {
                result.put(key, sanitizedValue(value));
            }
        });
        return Collections.unmodifiableMap(result);
    }

    private static Object sanitizedValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                String name = String.valueOf(key);
                String normalized = name.toLowerCase(java.util.Locale.ROOT);
                if (!normalized.matches(".*(secret|token|password|api[_-]?key|authorization).*")) {
                    result.put(name, sanitizedValue(item));
                }
            });
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof Collection<?> values) {
            return values.stream().map(TeamMemberTransport::sanitizedValue).toList();
        }
        return value;
    }
}
