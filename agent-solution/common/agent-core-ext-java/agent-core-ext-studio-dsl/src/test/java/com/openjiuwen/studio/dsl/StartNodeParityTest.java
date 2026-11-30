/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;
import com.openjiuwen.studio.dsl.store.InMemoryConversationValsStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * P1 Start parity vs Python {@code jiuwen.extension.workflow_node.start.Start}.
 *
 * @since 2026-08-25
 */

class StartNodeParityTest {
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
    void validatesRequiredUserFields() {
        var exec =
                FlowStartNode.fromConfigs(
                        "s",
                        Map.of(
                                "userFields",
                                Map.of(
                                        "inputs",
                                        List.of(
                                                Map.of(
                                                        "id",
                                                        "name",
                                                        "required",
                                                        true,
                                                        "type",
                                                        "string")))));
        NodeSessionApi nullSession = null;
        assertThatThrownBy(
                        () ->
                                exec.invoke(
                                        Map.of("userFields", Map.of()),
                                        nullSession,
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Missing required variables");
    }

    @Test
    void fillsDefaultsAndBuildsMemoryFromPreDefinedSessionVars() {
        var exec = createStartNodeWithDefaultsAndMemory();
        NodeSessionApi nullSession = null;
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        exec.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(
                                                "global_variables",
                                                Map.of("conversationId", "c1", "appId", "wf-1"))),
                                nullSession,
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        assertThat(out.get("userFields")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("greeting")).isEqualTo("hi");
        assertThat(out.get("memory")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> memory = (Map<String, Object>) out.get("memory");
        assertThat(memory.get("topic")).isEqualTo("t0");
        assertThat(out.get("systemFields")).isInstanceOf(Map.class);
    }

    /**
     * M11 / Python {@code start._fill_default_values}: a {@code None} input does not override the
     * declared default — the controller calling a sub-workflow hands over schema-filled {@code None}s.
     */
    @Test
    void explicitNullDoesNotOverrideDefault() {
        var exec = createStartNodeWithDefaultsAndMemory();
        Map<String, Object> userFields = new HashMap<>();
        userFields.put("greeting", null);
        NodeSessionApi nullSession = null;
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) exec.invoke(
                        Map.of("userFields", userFields),
                        nullSession,
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("greeting")).isEqualTo("hi");
    }

    /**
     * M11 companion: {@code None} for a field <em>without</em> a default is still carried through —
     * Python only skips the assignment when the key exists in {@code default_maps}.
     */
    @Test
    void explicitNullWithoutDefaultIsKept() {
        var exec = createStartNodeWithDefaultsAndMemory();
        Map<String, Object> userFields = new HashMap<>();
        userFields.put("optional", null);
        NodeSessionApi nullSession = null;
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) exec.invoke(
                        Map.of("userFields", userFields),
                        nullSession,
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsKey("optional");
        assertThat(uf.get("optional")).isNull();
    }

    @Test
    void redisRoundTrip_mergesStoredSessionVars() {
        store.setMap("global.vals.wf-1.c1", Map.of("topic", "from-redis"), 1000);
        var exec =
                FlowStartNode.fromConfigs(
                        "s",
                        Map.of(
                                "preDefinedFields",
                                Map.of(
                                        "inputs",
                                        List.of(
                                                Map.of(
                                                        "id",
                                                        "memory",
                                                        "storage_method",
                                                        "assignment",
                                                        "aging_level",
                                                        "session",
                                                        "schema",
                                                        List.of(
                                                                Map.of(
                                                                        "id",
                                                                        "topic",
                                                                        "type",
                                                                        "string",
                                                                        "default_value",
                                                                        "t0",
                                                                        "storage_method",
                                                                        "assignment",
                                                                        "aging_level",
                                                                        "session")))))));

        NodeSessionApi nullSession = null;
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        exec.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(
                                                "global_variables",
                                                Map.of("conversationId", "c1", "appId", "wf-1"))),
                                nullSession,
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> memory = (Map<String, Object>) out.get("memory");
        assertThat(memory.get("topic")).isEqualTo("from-redis");
    }

    @Test
    void userInputMemory_persistsToStore() {
        var exec =
                FlowStartNode.fromConfigs(
                        "s",
                        Map.of(
                                "preDefinedFields",
                                Map.of(
                                        "inputs",
                                        List.of(
                                                Map.of(
                                                        "id",
                                                        "memory",
                                                        "storage_method",
                                                        "assignment",
                                                        "aging_level",
                                                        "session",
                                                        "schema",
                                                        List.of(
                                                                Map.of(
                                                                        "id",
                                                                        "topic",
                                                                        "type",
                                                                        "string",
                                                                        "default_value",
                                                                        "t0",
                                                                        "storage_method",
                                                                        "assignment",
                                                                        "aging_level",
                                                                        "session")))))));

        NodeSessionApi nullSession = null;
        exec.invoke(
                Map.of(
                        "userFields",
                        Map.of(
                                "global_variables",
                                Map.of("conversationId", "c1", "appId", "wf-1", "topic", "user-set"))),
                nullSession,
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        assertThat(store.getMap("global.vals.wf-1.c1").get("topic")).isEqualTo("user-set");
    }

    @Test
    void redisColdStart_doesNotPersistUndefinedDefaults() {
        var exec = createStartNodeWithTopicAndOtherMemorySchema();
        NodeSessionApi nullSession = null;
        exec.invoke(
                Map.of(
                        "userFields",
                        Map.of(
                                "global_variables",
                                Map.of("conversationId", "c1", "appId", "wf-1", "topic", "user-set"))),
                nullSession,
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        Map<String, Object> stored = store.getMap("global.vals.wf-1.c1");
        assertThat(stored.get("topic")).isEqualTo("user-set");
        assertThat(stored).doesNotContainKey("other");
    }

    private static FlowStartNode createStartNodeWithDefaultsAndMemory() {
        return FlowStartNode.fromConfigs(
                "s",
                Map.of(
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "greeting",
                                                "required",
                                                false,
                                                "default_value",
                                                "hi",
                                                "type",
                                                "string"))),
                        "preDefinedFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "memory",
                                                "type",
                                                "object",
                                                "storage_method",
                                                "assignment",
                                                "aging_level",
                                                "session",
                                                "schema",
                                                List.of(
                                                        Map.of(
                                                                "id",
                                                                "topic",
                                                                "type",
                                                                "string",
                                                                "default_value",
                                                                "t0",
                                                                "storage_method",
                                                                "assignment",
                                                                "aging_level",
                                                                "session")))))));
    }

    private static FlowStartNode createStartNodeWithTopicAndOtherMemorySchema() {
        return FlowStartNode.fromConfigs(
                "s",
                Map.of(
                        "preDefinedFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "memory",
                                                "storage_method",
                                                "assignment",
                                                "aging_level",
                                                "session",
                                                "schema",
                                                List.of(
                                                        Map.of(
                                                                "id",
                                                                "topic",
                                                                "type",
                                                                "string",
                                                                "default_value",
                                                                "t0",
                                                                "storage_method",
                                                                "assignment",
                                                                "aging_level",
                                                                "session"),
                                                        Map.of(
                                                                "id",
                                                                "other",
                                                                "type",
                                                                "string",
                                                                "default_value",
                                                                "o0",
                                                                "storage_method",
                                                                "assignment",
                                                                "aging_level",
                                                                "session")))))));
    }
}
