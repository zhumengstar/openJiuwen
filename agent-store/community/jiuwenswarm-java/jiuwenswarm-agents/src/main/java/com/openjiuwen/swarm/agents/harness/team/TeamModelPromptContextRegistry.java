/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Request-scope bridge between Team transports and the model-call rail. */
public final class TeamModelPromptContextRegistry {
    private static final Map<String, TeamModelPromptContext> CONTEXTS = new ConcurrentHashMap<>();

    private TeamModelPromptContextRegistry() {
    }

    /**
     * Register one conversation. A live conversation cannot be replaced by a
     * different Team member because that would permit prompt-state leakage.
     */
    public static ScopeHandle open(TeamModelPromptContext context) {
        TeamModelPromptContext previous = CONTEXTS.putIfAbsent(context.conversationId(), context);
        if (previous != null && previous != context) {
            throw new IllegalStateException("Team model prompt context is already active");
        }
        return new ScopeHandle(context);
    }

    /** Find the Team context for an Agent Runtime conversation ID. */
    public static Optional<TeamModelPromptContext> get(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(CONTEXTS.get(conversationId.strip()));
    }

    /** Idempotent ownership handle; only removes the exact context it opened. */
    public static final class ScopeHandle implements AutoCloseable {
        private final TeamModelPromptContext context;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ScopeHandle(TeamModelPromptContext context) {
            this.context = context;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                CONTEXTS.remove(context.conversationId(), context);
            }
        }
    }
}
