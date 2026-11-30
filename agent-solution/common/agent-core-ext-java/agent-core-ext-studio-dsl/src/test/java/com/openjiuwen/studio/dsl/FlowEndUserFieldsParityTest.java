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
 * H11 parity: End userFields must not overwrite upstream answer/result/response
 * (Python {@code user_fields = {**inputs, **outputs, **{"query": query}}}). Host mirror keys
 * use putIfAbsent only when the key is absent.
 *
 * @since 2026-09-28
 */
class FlowEndUserFieldsParityTest {
    @Test
    void invoke_preservesUpstreamAnswerResultResponse() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("query")).thenReturn("session-q");

        ComponentExecutable end =
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "rendered={{name}}"));

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(
                                                "name",
                                                "Ada",
                                                "answer",
                                                "upstream-answer",
                                                "result",
                                                "upstream-result",
                                                "response",
                                                "upstream-response")),
                                session,
                                null);

        assertThat(out.get("answer")).isEqualTo("rendered=Ada");

        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) out.get("userFields");
        assertThat(userFields).containsEntry("answer", "upstream-answer");
        assertThat(userFields).containsEntry("result", "upstream-result");
        assertThat(userFields).containsEntry("response", "upstream-response");
        assertThat(userFields).containsEntry("query", "session-q");
        assertThat(userFields).containsEntry("__terminal__", true);
    }

    @Test
    void invoke_mirrorsAnswerWhenAbsent() {
        ComponentExecutable end =
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "hi {{name}}"));

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        end.invoke(
                                Map.of("userFields", Map.of("name", "Bob")),
                                mock(NodeSessionApi.class),
                                null);

        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) out.get("userFields");
        assertThat(userFields).containsEntry("answer", "hi Bob");
        assertThat(userFields).containsEntry("result", "hi Bob");
        assertThat(userFields).containsEntry("response", "hi Bob");
    }

    @Test
    void stream_preservesUpstreamAnswer() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("query")).thenReturn("q");

        ComponentExecutable end =
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "tpl={{name}}"));

        Iterator<Object> it =
                end.stream(
                        Map.of(
                                "userFields",
                                Map.of("name", "Carol", "answer", "keep-me")),
                        session,
                        null);

        Map<String, Object> messageEnd = frameData(drain(it), StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(messageEnd).isNotEmpty();
        assertThat(String.valueOf(messageEnd.get("answer"))).contains("tpl=Carol");

        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) messageEnd.get("userFields");
        assertThat(userFields).containsEntry("answer", "keep-me");
        assertThat(userFields).containsEntry("query", "q");
    }

    private static List<Map<String, Object>> drain(Iterator<Object> it) {
        List<Map<String, Object>> frames = new ArrayList<>();
        while (it.hasNext()) {
            Object next = it.next();
            if (next instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) m;
                frames.add(frame);
            }
        }
        return frames;
    }

    private static Map<String, Object> frameData(List<Map<String, Object>> frames, String type) {
        for (Map<String, Object> frame : frames) {
            if (type.equals(String.valueOf(frame.get("type")))) {
                Object data = frame.get("data");
                if (data instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    return copy;
                }
            }
        }
        return Map.of();
    }
}
