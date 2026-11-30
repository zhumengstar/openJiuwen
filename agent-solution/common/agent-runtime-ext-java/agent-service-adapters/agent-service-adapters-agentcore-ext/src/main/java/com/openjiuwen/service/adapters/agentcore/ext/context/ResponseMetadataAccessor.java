/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.context;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Accessor for the request-scoped response metadata collected by an AgentCore
 * execution.
 *
 * <p>The environment is deliberately separate from {@code runtime.request_context}:
 * request metadata describes the current input, while response metadata is
 * produced by the current execution and is exported only at successful
 * completion.</p>
 *
 * @since 0.1.1
 */
public final class ResponseMetadataAccessor {
    /** Session environment key reserved for response metadata. */
    public static final String RESPONSE_METADATA = "runtime.response_metadata";

    private static final String COLLECTOR = "runtime.response_metadata_collector";

    private ResponseMetadataAccessor() {
    }

    /**
     * Creates a collector owned by this request, retaining its identity across Core environment snapshots.
     *
     * @param envs environment of a new request session
     */
    public static void initialize(Map<String, Object> envs) {
        Map<String, Object> values = new LinkedHashMap<>();
        envs.put(RESPONSE_METADATA, values);
        envs.put(COLLECTOR, new Collector(values));
    }

    /**
     * Returns an isolated snapshot. Mutating the returned map cannot mutate the
     * active Session environment.
     *
     * @param session request-scoped AgentCore Session
     * @return copied metadata, or an empty map for unsupported sessions
     */
    public static Map<String, Object> snapshot(Object session) {
        return collectedMetadata(session).map(ResponseMetadataAccessor::copyMap).orElseGet(Map::of);
    }

    /**
     * Adds one response metadata entry.
     *
     * @param session request-scoped AgentCore Session
     * @param key metadata key
     * @param value metadata value
     */
    @SuppressWarnings("unchecked")
    public static void put(Object session, String key, Object value) {
        if (key == null || key.isBlank()) {
            return;
        }
        collectedMetadata(session).ifPresent(map -> {
            synchronized (map) {
                ((Map<String, Object>) map).put(key, copyValue(value));
            }
        });
    }

    /**
     * Adds response metadata entries to the active request Session.
     *
     * @param session request-scoped AgentCore Session
     * @param values metadata entries to add
     */
    public static void putAll(Object session, Map<String, ?> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        values.forEach((key, value) -> put(session, key, value));
    }

    /**
     * Clears metadata collected by the current request.
     *
     * @param session request-scoped AgentCore Session
     */
    public static void clear(Object session) {
        collectedMetadata(session).ifPresent(map -> {
            synchronized (map) {
                map.clear();
            }
        });
    }

    /**
     * Removes one metadata entry from the current request.
     *
     * @param session request-scoped AgentCore Session
     * @param key metadata key to remove
     */
    public static void remove(Object session, String key) {
        collectedMetadata(session).ifPresent(map -> {
            synchronized (map) {
                map.remove(key);
            }
        });
    }

    private static Optional<Map<?, ?>> collectedMetadata(Object session) {
        if (session instanceof AgentSession agentSession) {
            return collectedMetadata(agentSession.getEnv(RESPONSE_METADATA), agentSession.getEnv(COLLECTOR));
        }
        if (session instanceof AgentSessionApi api) {
            Map<String, Object> envs = api.getEnvs();
            return collectedMetadata(envs.get(RESPONSE_METADATA), envs.get(COLLECTOR));
        }
        return Optional.empty();
    }

    private static Optional<Map<?, ?>> collectedMetadata(Object metadata, Object collector) {
        // Removing the response channel disables collection for isolated local child sessions.
        if (!(metadata instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        return Optional.of(collector instanceof Collector bound ? bound.values() : map);
    }

    // Core copies Maps and Lists in getEnvs(), while preserving other request objects by reference.
    // Keep this reference out of serialized environments and keep snapshots detached via copyMap().
    private record Collector(@JsonIgnore Map<String, Object> values) { }

    static Map<String, Object> copyMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        synchronized (map) {
            map.forEach((key, value) -> {
                if (key != null) {
                    copy.put(String.valueOf(key), copyValue(value));
                }
            });
        }
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return copyMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }
}
