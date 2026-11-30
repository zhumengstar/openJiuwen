/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent.prompt;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local bridge between E2A request metadata and DeepAgent model-call rails. */
public final class RuntimePromptContextRegistry {
    private static final String TEAM_CONVERSATION_MARKER = "-team-";
    private static final Map<String, RuntimePromptContext> CONTEXTS = new ConcurrentHashMap<>();

    private RuntimePromptContextRegistry() {
    }

    /** Store or replace the latest non-secret runtime context for a conversation. */
    public static void put(RuntimePromptContext context) {
        if (context != null) {
            CONTEXTS.put(context.sessionId(), context);
        }
    }

    /** Find the runtime context used by the active model call. */
    public static Optional<RuntimePromptContext> get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String normalized = sessionId.strip();
        RuntimePromptContext exact = CONTEXTS.get(normalized);
        if (exact != null) {
            return Optional.of(exact);
        }

        // Team member runtimes use <session-id>-team-<member-id> as their
        // AgentCore conversation ID. The browser-facing runtime context is
        // owned by the parent session, so resolve that context for every
        // member rather than falling back to an incorrect agent/unknown view.
        return CONTEXTS.entrySet().stream()
                .filter(entry -> normalized.startsWith(entry.getKey() + TEAM_CONVERSATION_MARKER))
                .max((left, right) -> Integer.compare(left.getKey().length(), right.getKey().length()))
                .map(Map.Entry::getValue);
    }

    /** Remove one conversation after its runtime is explicitly released. */
    public static void remove(String sessionId) {
        if (sessionId != null) {
            CONTEXTS.remove(sessionId.strip());
        }
    }

    /** Clear all contexts during AgentServer shutdown. */
    public static void clear() {
        CONTEXTS.clear();
    }
}
