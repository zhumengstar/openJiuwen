/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableEngine;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;
import com.openjiuwen.studio.dsl.store.InMemoryConversationValsStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

/**
 * Onsite FEAT-031: session-var {@code default_value} that is a {@code ${…}} ref must resolve
 * against Start userFields before seeding {@code memory} / {@code MEMORY_VARIABLE} — never persist
 * the template literal.
 *
 * @since 2026-09-30
 */
class FlowStartDefaultValueRefParityTest {
    private InMemoryConversationValsStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryConversationValsStore();
        ConversationValsStores.setDefault(store);
    }

    @AfterEach
    void tearDown() {
        ConversationValsStores.setDefault(null);
        ConversationValsStores.memoryStore().clear();
    }

    @Test
    void resolveRefs_hyphenPath_fromInputs() {
        Map<String, Object> defs =
                Map.of("LLMsessionId", "${node-start.userFields.LLM-sessionId}");
        Map<String, Object> uf = Map.of("LLM-sessionId", "sess-live");
        Map<String, Object> out = FlowStartAssignmentSupport.resolveDefaultValueRefs(defs, uf);
        assertThat(out.get("LLMsessionId")).isEqualTo("sess-live");
    }

    @Test
    void resolveRefs_underscorePath_fromInputs() {
        Map<String, Object> defs =
                Map.of("LLMsessionId", "${node_start.userFields.LLM-sessionId}");
        Map<String, Object> uf = Map.of("LLM-sessionId", "sess-us");
        Map<String, Object> out = FlowStartAssignmentSupport.resolveDefaultValueRefs(defs, uf);
        assertThat(out.get("LLMsessionId")).isEqualTo("sess-us");
    }

    @Test
    void resolveRefs_missing_returnsNullNotTemplate() {
        Map<String, Object> defs =
                Map.of("LLMsessionId", "${node-start.userFields.LLM-sessionId}");
        Map<String, Object> out = FlowStartAssignmentSupport.resolveDefaultValueRefs(defs, Map.of());
        assertThat(out.get("LLMsessionId")).isNull();
        assertThat(out.values()).doesNotContain("${node-start.userFields.LLM-sessionId}");
    }

    @Test
    void resolveRefs_plainLiteral_unchanged() {
        Map<String, Object> defs = Map.of("topic", "t0");
        Map<String, Object> out =
                FlowStartAssignmentSupport.resolveDefaultValueRefs(defs, Map.of("x", 1));
        assertThat(out.get("topic")).isEqualTo("t0");
    }

    @Test
    void resolveRefs_otherNodePath_doesNotStealStartLeaf() {
        Map<String, Object> defs =
                Map.of("orderId", "${other_node.userFields.orderId}");
        Map<String, Object> uf = Map.of("orderId", "from-start");
        Map<String, Object> out = FlowStartAssignmentSupport.resolveDefaultValueRefs(defs, uf);
        assertThat(out.get("orderId")).isNull();
        assertThat(FlowStartAssignmentSupport.allowsSimpleNameFallback("other_node.userFields.orderId"))
                .isFalse();
        assertThat(FlowStartAssignmentSupport.allowsSimpleNameFallback("node_start.userFields.orderId"))
                .isTrue();
    }

    @Test
    void startInvoke_seedsResolvedMemory_notTemplate() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("workflow_id")).thenReturn("wf-1");
        when(session.getSessionId()).thenReturn("c1");

        FlowStartNode start = FlowStartNode.fromConfigs("node_start", sessionVarConfigWithRefDefault());
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        start.invoke(hostInputsWithSessionId("sess-from-host"), session, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> memory = (Map<String, Object>) out.get("memory");
        assertThat(memory.get("LLMsessionId")).isEqualTo("sess-from-host");
        assertMemoryGlobalResolved(session, "sess-from-host");
    }

    @Test
    void startInvoke_pollutedRedisTemplate_fallsBackToResolved() {
        // Legacy Redis pollution must not override this-round resolved default_value.
        store.setMap(
                "global.vals.wf-1.c1",
                Map.of("LLMsessionId", "${node-start.userFields.LLM-sessionId}"),
                3600);

        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("workflow_id")).thenReturn("wf-1");
        when(session.getSessionId()).thenReturn("c1");

        FlowStartNode start = FlowStartNode.fromConfigs("node_start", sessionVarConfigWithRefDefault());
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        start.invoke(hostInputsWithSessionId("sess-from-host"), session, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> memory = (Map<String, Object>) out.get("memory");
        assertThat(memory.get("LLMsessionId")).isEqualTo("sess-from-host");
        assertMemoryGlobalResolved(session, "sess-from-host");
    }

    @Test
    void preferStoredOrDefault_templateFallsBackToResolved() {
        Map<String, Object> stored =
                Map.of("LLMsessionId", "${node-start.userFields.LLM-sessionId}");
        assertThat(FlowStartEngine.preferStoredOrDefault(stored, "LLMsessionId", "sess-from-host"))
                .isEqualTo("sess-from-host");
        assertThat(FlowStartEngine.preferStoredOrDefault(stored, "LLMsessionId", null)).isNull();
        assertThat(
                        FlowStartEngine.preferStoredOrDefault(
                                Map.of("LLMsessionId", "kept"), "LLMsessionId", "def"))
                .isEqualTo("kept");
    }

    @Test
    void sanitizePersistedValue_refTemplate_becomesNull() {
        assertThat(
                        FlowSetVariableEngine.sanitizePersistedValue(
                                "${node-start.userFields.LLM-sessionId}"))
                .isNull();
        assertThat(FlowSetVariableEngine.sanitizePersistedValue("ok")).isEqualTo("ok");
    }

    private static Map<String, Object> sessionVarConfigWithRefDefault() {
        Map<String, Object> field =
                Map.of(
                        "id",
                        "LLMsessionId",
                        "type",
                        "string",
                        "default_value",
                        "${node-start.userFields.LLM-sessionId}",
                        "storage_method",
                        "assignment",
                        "aging_level",
                        "session");
        Map<String, Object> memory =
                Map.of(
                        "id",
                        "memory",
                        "storage_method",
                        "assignment",
                        "aging_level",
                        "session",
                        "schema",
                        List.of(field));
        return Map.of("preDefinedFields", Map.of("inputs", List.of(memory)));
    }

    private static Map<String, Object> hostInputsWithSessionId(String sessionId) {
        return Map.of(
                "userFields",
                Map.of(
                        "LLM-sessionId",
                        sessionId,
                        "global_variables",
                        Map.of("conversationId", "c1", "appId", "wf-1")));
    }

    @SuppressWarnings("unchecked")
    private static void assertMemoryGlobalResolved(NodeSessionApi session, String expected) {
        ArgumentCaptor<Map<String, Object>> globalCaptor = ArgumentCaptor.forClass(Map.class);
        verify(session, atLeastOnce()).updateGlobalState(globalCaptor.capture());
        boolean sawResolved =
                globalCaptor.getAllValues().stream()
                        .anyMatch(m -> expected.equals(m.get("MEMORY_VARIABLE.LLMsessionId")));
        assertThat(sawResolved).isTrue();
        boolean sawTemplate =
                globalCaptor.getAllValues().stream()
                        .anyMatch(
                                m -> {
                                    Object v = m.get("MEMORY_VARIABLE.LLMsessionId");
                                    return v != null && String.valueOf(v).contains("${");
                                });
        assertThat(sawTemplate).isFalse();
    }
}
