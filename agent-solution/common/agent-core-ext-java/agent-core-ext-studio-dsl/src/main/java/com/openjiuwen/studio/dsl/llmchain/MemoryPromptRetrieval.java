/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import java.util.Optional;

/**
 * Hook for Python {@code agent_runtime.memory.memory_retrieval.retrieve_memory_prompt}.
 *
 * <p>LTM wiring is deferred until {@code agent-core-memory-java} is published to the CI Maven
 * mirror. Production returns empty (soft no-op). Unit tests may inject a {@link Backend}.
 *
 * @since 2026-08-28
 */
public final class MemoryPromptRetrieval {
    private static volatile Backend backend = MemoryPromptRetrieval::unsupported;

    private MemoryPromptRetrieval() {}

    /**
     * Test-only override (production always returns empty until LTM is re-wired).
     *
     * @param b backend or null to reset
     */
    static void setBackendForTests(Backend b) {
        backend = b == null ? MemoryPromptRetrieval::unsupported : b;
    }

    /**
     * Retrieve and format long-term memory for controller-mode LLM injection.
     *
     * @param userId user id
     * @param scopeId memory repo / scope id
     * @param query user query
     * @return formatted prompt, or empty when LTM is not wired / missing args / soft failure
     */
    public static Optional<String> retrieveMemoryPrompt(String userId, String scopeId, String query) {
        return backend.retrieve(userId, scopeId, query);
    }

    private static Optional<String> unsupported(String userId, String scopeId, String query) {
        return Optional.empty();
    }

    @FunctionalInterface
    interface Backend {
        /**
         * retrieve.
         *
         * @param userId user id
         * @param scopeId scope id
         * @param query query
         * @return formatted memory prompt
         */
        Optional<String> retrieve(String userId, String scopeId, String query);
    }
}
