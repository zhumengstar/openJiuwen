/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.store.InMemoryConversationValsStore;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit parity for Python {@code start.py} helpers / Redis cold-start / request fill.
 *
 * @since 2026-08-26
 */

class FlowStartEngineTest {
    @Test
    void transformType_booleanMatchesPythonBool() {
        assertThat(FlowStartAssignmentSupport.transformType("boolean", "false")).isEqualTo(true);
        assertThat(FlowStartAssignmentSupport.transformType("boolean", "")).isNull();
        assertThat(FlowStartAssignmentSupport.transformType("boolean", Boolean.FALSE)).isEqualTo(false);
    }

    @Test
    void transformType_objectParsesJsonString() {
        // Python start.py _to_object：object 默认值以 JSON 字符串声明时解析为 dict
        Object parsed = FlowStartAssignmentSupport.transformType(
                "object", "{\"payCard\":\"换个付款卡\",\"selectedPayCard\":\"622\"}");
        assertThat(parsed).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) parsed).get("payCard")).isEqualTo("换个付款卡");
        // 非法 JSON 保持原值（Python 记录错误后返回原值）
        assertThat(FlowStartAssignmentSupport.transformType("object", "not-json")).isEqualTo("not-json");
    }

    @Test
    void extractSessionVarDefs_prefersObjectDefaultOverSubFieldDefaults() {
        Map<String, Object> payer = new LinkedHashMap<>();
        payer.put("storage_method", "assignment");
        payer.put("aging_level", "session");
        payer.put("id", "payer");
        payer.put("type", "object");
        payer.put("default_value", "{\"payCard\":\"换个付款卡\",\"selectedPayCard\":\"622\"}");
        payer.put("schema", List.of(
                Map.of("id", "payCard", "type", "string", "default_value", ""),
                Map.of("id", "selectedPayCard", "type", "string", "default_value", "")));

        Map<String, Object> defs = FlowStartAssignmentSupport.extractSessionVarDefs(
                List.of(Map.of("id", "memory", "type", "object", "schema", List.of(payer))));

        assertThat(defs).containsKey("payer");
        assertThat(((Map<?, ?>) defs.get("payer")).get("payCard")).isEqualTo("换个付款卡");
    }

    @Test
    void extractSessionVarDefs_assemblesSubFieldDefaultsWhenEmpty() {
        Map<String, Object> payer = new LinkedHashMap<>();
        payer.put("storage_method", "assignment");
        payer.put("aging_level", "session");
        payer.put("id", "payer");
        payer.put("type", "object");
        payer.put("default_value", "");
        payer.put("schema", List.of(
                Map.of("id", "payCard", "type", "string", "default_value", "默认卡"),
                Map.of("id", "empty", "type", "string", "default_value", "")));

        Map<String, Object> defs = FlowStartAssignmentSupport.extractSessionVarDefs(
                List.of(Map.of("id", "memory", "type", "object", "schema", List.of(payer))));

        // 子字段默认值组装；空默认子字段跳过；key 保留（None 语义）
        Map<?, ?> payerValue = (Map<?, ?>) defs.get("payer");
        assertThat(payerValue.get("payCard")).isEqualTo("默认卡");
        assertThat(payerValue.containsKey("empty")).isFalse();
    }

    @Test
    void redisColdStart_saveDoesNotInventDefaults() {
        InMemoryConversationValsStore store = new InMemoryConversationValsStore();
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf-1",
                        store);
        Map<String, Object> defs = Map.of("topic", "t0", "other", "o0");
        engine.saveRedisSessionVars("wf-1", "c1", defs, Map.of("topic", "user-set"));
        Map<String, Object> stored = store.getMap("global.vals.wf-1.c1");
        assertThat(stored).containsEntry("topic", "user-set");
        assertThat(stored).doesNotContainKey("other");
    }

    @Test
    void assembleOutput_fillsFromRequestKey() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("_request")).thenReturn(Map.of("city", "SZ"));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        Map<String, Object> out = engine.assembleOutput(Map.of("query", "q"), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("city")).isEqualTo("SZ");
        assertThat(uf.get("query")).isEqualTo("q");
    }

    @Test
    void assembleOutput_projectsDeclaredArrayObjectFields() {
        // Python type_convert_outputs/force_convert: Start 的 messages 仅声明 role/content,
        // 控制器内部 agent_id 标签在节点边界被投影掉（意图工作流 prompt 对齐语料）。
        Map<String, Object> messageElement = Map.of(
                "id", "", "type", "object",
                "schema", List.of(
                        Map.of("id", "role", "type", "string"),
                        Map.of("id", "content", "type", "string")));
        Map<String, Object> messagesDef = Map.of(
                "id", "messages", "type", "array", "schema", messageElement);
        Map<String, Object> configs = Map.of(
                "userFields", Map.of("outputs", List.of(messagesDef)));
        NodeSessionApi session = mock(NodeSessionApi.class);
        FlowStartEngine engine = new FlowStartEngine(
                "s", FlowStartConfig.fromNodeConfigs(configs, "s"), "wf",
                new InMemoryConversationValsStore());

        Map<String, Object> out = engine.assembleOutput(
                Map.of("messages", List.of(Map.of(
                        "role", "user", "content", "从储蓄卡转转账200元",
                        "agent_id", "0c6aea5d-95e4-4339-8d53-6f9ced538b7a"))),
                Map.of(), session);

        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) uf.get("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0))
                .as("declared message schema is {role, content} — agent_id must be dropped")
                .containsEntry("role", "user")
                .containsEntry("content", "从储蓄卡转转账200元")
                .doesNotContainKey("agent_id");
    }

    @Test
    void assembleOutput_dialogueHistoryFromIoState() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("io_state"))
                .thenReturn(Map.of("dialogueHistory", List.of(Map.of("role", "assistant", "content", "hi"))));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        Map<String, Object> out = engine.assembleOutput(Map.of("query", "q"), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) out.get("systemFields");
        assertThat(sf.get("dialogueHistory")).isInstanceOf(List.class);
        assertThat((List<?>) sf.get("dialogueHistory")).hasSize(1);
    }

    @Test
    void l23_missingConversationHistoryKey_doesNotAppendUserTurn() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("io_state")))
                .thenReturn(Map.of("global_variables", Map.of("sys", Map.of("userId", "u1"))));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        Map<String, Object> out = engine.assembleOutput(Map.of("query", "hello"), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) out.get("systemFields");
        assertThat(sf.get("conversationHistory")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> sys = (Map<String, Object>) sf.get("sys");
        assertThat(sys).doesNotContainKey("conversationHistory");
        assertThat(sys).containsEntry("userId", "u1");
    }

    @Test
    void l23_existingConversationHistory_appendsUserTurn() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("io_state")))
                .thenReturn(
                        Map.of(
                                "global_variables",
                                Map.of(
                                        "sys",
                                        Map.of(
                                                "conversationHistory",
                                                List.of(Map.of("role", "assistant", "content", "hi"))))));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        Map<String, Object> out = engine.assembleOutput(Map.of("query", "hello"), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) out.get("systemFields");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) sf.get("conversationHistory");
        assertThat(history).hasSize(2);
        assertThat(history.get(1)).containsEntry("role", "user").containsEntry("content", "hello");
    }

    @Test
    void assembleOutput_topLevelIoQuery_beatsStaleStartOutput() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("io_state")))
                .thenReturn(
                        Map.of(
                                "query",
                                "fresh-top",
                                "node_start",
                                Map.of("systemFields", Map.of("query", "stale-start"))));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        // Blank current input → must prefer top-level io_state.query over nested Start.
        Map<String, Object> out = engine.assembleOutput(Map.of("query", ""), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) out.get("systemFields");
        assertThat(sf.get("query")).isEqualTo("fresh-top");
    }

    @Test
    void assembleOutput_blankTopLevel_fallsBackToStartQuery() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState(eq("io_state")))
                .thenReturn(
                        Map.of(
                                "query",
                                "",
                                "node_start",
                                Map.of("systemFields", Map.of("query", "from-start"))));
        FlowStartEngine engine =
                new FlowStartEngine(
                        "s",
                        FlowStartConfig.fromNodeConfigs(Map.of(), "s"),
                        "wf",
                        new InMemoryConversationValsStore());
        Map<String, Object> out = engine.assembleOutput(Map.of(), Map.of(), session);
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) out.get("systemFields");
        assertThat(sf.get("query")).isEqualTo("from-start");
    }
}
