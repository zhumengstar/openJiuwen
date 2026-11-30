/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Controller-mode memory inject parity with Python {@code _inject_retrieved_memory}.
 *
 * @since 2026-08-28
 */
class MemoryPromptRetrievalTest {
    @AfterEach
    void tearDown() {
        MemoryPromptRetrieval.setBackendForTests(null);
    }

    @Test
    void injectRetrievedMemory_insertsBeforeLastUserMessage() {
        MemoryPromptRetrieval.setBackendForTests(
                (userId, scopeId, query) -> Optional.of("MEM:" + userId + ":" + scopeId + ":" + query));

        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("enable_memory_retrieve"))).thenReturn(true);
        when(session.getGlobalState(eq("memory_repo_id"))).thenReturn("repo-1");
        when(session.getGlobalState(eq("global_variables")))
                .thenReturn(Map.of("userId", "Alice", "sys", Map.of()));

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(msg("system", "sys"));
        messages.add(msg("user", "hello"));
        messages.add(msg("assistant", "hi"));
        messages.add(msg("user", "latest"));

        LlmChainPrompt.injectRetrievedMemory(messages, Map.of("query", "q1"), session);

        assertThat(messages).hasSize(5);
        assertThat(messages.get(3).get("role")).isEqualTo("user");
        assertThat(messages.get(3).get("content")).isEqualTo("MEM:Alice:repo-1:q1");
        assertThat(messages.get(4).get("content")).isEqualTo("latest");
    }

    @Test
    void injectRetrievedMemory_skipsWhenDisabled() {
        MemoryPromptRetrieval.setBackendForTests((u, s, q) -> Optional.of("should-not-appear"));
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("enable_memory_retrieve"))).thenReturn(false);

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(msg("user", "only"));
        LlmChainPrompt.injectRetrievedMemory(messages, Map.of("query", "q"), session);
        assertThat(messages).hasSize(1);
    }

    @Test
    void retrieveMemoryPrompt_blankArgsEmpty() {
        assertThat(MemoryPromptRetrieval.retrieveMemoryPrompt("", "s", "q")).isEmpty();
        assertThat(MemoryPromptRetrieval.retrieveMemoryPrompt("u", "", "q")).isEmpty();
        assertThat(MemoryPromptRetrieval.retrieveMemoryPrompt("u", "s", "")).isEmpty();
    }

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }
}
