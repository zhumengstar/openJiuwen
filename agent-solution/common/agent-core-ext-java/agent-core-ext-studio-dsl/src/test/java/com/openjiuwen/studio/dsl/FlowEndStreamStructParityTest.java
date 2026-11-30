/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * H10 parity: End stream/transform must render struct_output_template and carry think/query
 * (Python {@code end.py} stream / transform paths).
 *
 * @since 2026-09-28
 */
class FlowEndStreamStructParityTest {
    @Test
    void stream_rendersStructAndFillsThinkAndQuery() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("query")).thenReturn("user-q");

        ComponentExecutable end =
                FlowEndNode.fromConfigs(
                        "end",
                        Map.of(
                                "responseTemplate",
                                "Hello {{name}}!",
                                "enable_struct_message",
                                true,
                                "struct_output_template",
                                "{\"greeting\":\"{{_NODE_OUTPUT}}\",\"user\":\"{{name}}\"}"));

        Iterator<Object> it =
                end.stream(
                        Map.of(
                                "userFields",
                                Map.of(
                                        "name",
                                        "Alice",
                                        "_reasoning_content",
                                        "thinking-here")),
                        session,
                        null);

        List<Map<String, Object>> frames = drain(it);
        Map<String, Object> messageEnd = frameData(frames, StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(messageEnd).isNotEmpty();
        assertThat(String.valueOf(messageEnd.get("answer")))
                .contains("Alice")
                .contains("Hello Alice");
        assertThat(String.valueOf(messageEnd.get("origin_answer"))).contains("Hello Alice");
        assertThat(messageEnd.get("think")).isEqualTo("thinking-here");

        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) messageEnd.get("userFields");
        assertThat(userFields).containsEntry("query", "user-q");
        assertThat(String.valueOf(userFields.get("struct_answer"))).contains("Alice");

        Map<String, Object> wfEnd = frameData(frames, StudioStreamFrames.WORKFLOW_END);
        assertThat(wfEnd).isNotEmpty();
        assertThat(wfEnd.containsKey("think")).isFalse();
    }

    @Test
    void stream_missingStructTemplateVar_filledWithResponseValue() {
        // H10 / oracle end.py: {{missing}} absent from inputs → filled with response_value.
        NodeSessionApi session = mock(NodeSessionApi.class);
        ComponentExecutable end =
                FlowEndNode.fromConfigs(
                        "end",
                        Map.of(
                                "responseTemplate",
                                "Hello!",
                                "enable_struct_message",
                                true,
                                "struct_output_template",
                                "{\"text\":\"{{missing}}\"}"));

        Iterator<Object> it = end.stream(Map.of("userFields", Map.of()), session, null);
        List<Map<String, Object>> frames = drain(it);

        Map<String, Object> messageEnd = frameData(frames, StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(messageEnd).isNotEmpty();
        // Rendered struct uses response text for the missing placeholder.
        assertThat(String.valueOf(messageEnd.get("answer"))).contains("Hello!");
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) messageEnd.get("userFields");
        assertThat(String.valueOf(uf.get("struct_answer"))).contains("Hello!");
    }

    @Test
    void transform_missingStructTemplateVar_inVariablesMap() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        ComponentExecutable end =
                FlowEndNode.fromConfigs(
                        "end",
                        Map.of(
                                "responseTemplate",
                                "RV",
                                "isStructMessage",
                                true,
                                "struct_output_template",
                                "x={{ghost}}"));

        Iterator<Object> it = end.transform(Map.of("userFields", Map.of()), session, null);
        List<Map<String, Object>> frames = drain(it);
        Map<String, Object> structFrame =
                frames.stream()
                        .filter(f -> StudioStreamFrames.STRUCT_OUTPUT.equals(String.valueOf(f.get("type"))))
                        .findFirst()
                        .orElse(Map.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) structFrame.get("data");
        assertThat(data).isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> variables = (Map<String, Object>) data.get("variables");
        assertThat(variables).containsEntry("ghost", "RV");
    }

    @Test
    void transform_emitsStructOutputFrameBeforeMessageEnd() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("query")).thenReturn("q2");

        ComponentExecutable end =
                FlowEndNode.fromConfigs(
                        "end",
                        Map.of(
                                "responseTemplate",
                                "{{answer}}",
                                "isStructMessage",
                                true,
                                "struct_output_template",
                                "wrap={{_NODE_OUTPUT}}"));

        Iterator<Object> it =
                end.transform(Map.of("userFields", Map.of("answer", "raw-text")), session, null);

        List<Map<String, Object>> frames = drain(it);
        assertThat(frames.stream().map(f -> f.get("type")))
                .contains(StudioStreamFrames.STRUCT_OUTPUT, StudioStreamFrames.MESSAGE_NODE_END);

        int structIdx = indexOfType(frames, StudioStreamFrames.STRUCT_OUTPUT);
        int msgIdx = indexOfType(frames, StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(structIdx).isGreaterThanOrEqualTo(0);
        assertThat(msgIdx).isGreaterThan(structIdx);

        @SuppressWarnings("unchecked")
        Map<String, Object> structData = (Map<String, Object>) frames.get(structIdx).get("data");
        assertThat(structData).containsKey("struct_output_template").containsKey("variables");

        Map<String, Object> messageEnd = frameData(frames, StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(String.valueOf(messageEnd.get("answer"))).contains("wrap=raw-text");
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) messageEnd.get("userFields");
        assertThat(uf).containsEntry("query", "q2");
    }

    private static List<Map<String, Object>> drain(Iterator<Object> it) {
        List<Map<String, Object>> out = new ArrayList<>();
        while (it.hasNext()) {
            Object next = it.next();
            if (next instanceof Map<?, ?> m) {
                Map<String, Object> copy = new java.util.LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                out.add(copy);
            }
        }
        return out;
    }

    private static Map<String, Object> frameData(List<Map<String, Object>> frames, String type) {
        for (Map<String, Object> f : frames) {
            if (type.equals(String.valueOf(f.get("type")))) {
                Object data = f.get("data");
                if (data instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    return copy;
                }
            }
        }
        return Map.of();
    }

    private static int indexOfType(List<Map<String, Object>> frames, String type) {
        for (int i = 0; i < frames.size(); i++) {
            if (type.equals(String.valueOf(frames.get(i).get("type")))) {
                return i;
            }
        }
        return -1;
    }
}
