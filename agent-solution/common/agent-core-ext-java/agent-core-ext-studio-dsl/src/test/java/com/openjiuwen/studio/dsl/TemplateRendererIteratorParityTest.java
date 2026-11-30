/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.nodes.FlowCardNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * H12 parity: Message/Card template render must consume Iterator/Iterable stream vars as text
 * (Python {@code render_stream} / End {@code expandTemplateChunks}), not {@code Itr@…} toString.
 *
 * @since 2026-09-28
 */
class TemplateRendererIteratorParityTest {
    @Test
    void render_drainsIteratorPlaceholder() {
        Iterator<String> chunks = List.of("Hel", "lo", "!", " world").iterator();
        String out = TemplateRenderer.render("say={{answer}}", Map.of("answer", chunks));
        assertThat(out).isEqualTo("say=Hello! world");
        assertThat(out).doesNotContain("Itr@");
    }

    @Test
    void render_drainsIterablePlaceholder() {
        String out =
                TemplateRenderer.render(
                        "x={{answer}}", Map.of("answer", List.of("a", "b", "c")));
        assertThat(out).isEqualTo("x=abc");
    }

    @Test
    void render_keepsScalarAndMapUnchanged() {
        assertThat(TemplateRenderer.render("{{name}}", Map.of("name", "Ada"))).isEqualTo("Ada");
        assertThat(TemplateRenderer.render("${q}", Map.of("q", "hi"))).isEqualTo("hi");
    }

    @Test
    void messageInvoke_withIteratorAnswer_rendersJoinedText() {
        var node = FlowMessageNode.fromConfigs("msg", Map.of("template", "你好，{{answer}}！"));
        Iterator<String> chunks = List.of("开", "发", "者").iterator();
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        node.invoke(
                                Map.of("userFields", Map.of("answer", chunks)),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(out.get("result")).isEqualTo("你好，开发者！");
        assertThat(String.valueOf(out.get("result"))).doesNotContain("Itr@");
    }

    @Test
    void messageNode_stream_withIteratorAnswer_emitsPerChunkFrames() {
        var node = FlowMessageNode.fromConfigs("msg", Map.of("template", "{{answer}}"));
        Iterator<String> chunks = List.of("A", "B", "C").iterator();
        Iterator<Object> it =
                node.stream(Map.of("userFields", Map.of("answer", chunks)), mock(NodeSessionApi.class), null);
        List<Map<String, Object>> frames = new ArrayList<>();
        while (it.hasNext()) {
            Object next = it.next();
            if (next instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) m;
                frames.add(frame);
            }
        }
        // 3 MESSAGE_NODE_STREAM pieces + 1 MESSAGE_NODE_END
        assertThat(frames).hasSize(4);
        assertThat(frames.get(0).get("payload")).isEqualTo(Map.of("result", "A"));
        assertThat(frames.get(1).get("payload")).isEqualTo(Map.of("result", "B"));
        assertThat(frames.get(2).get("payload")).isEqualTo(Map.of("result", "C"));
        assertThat(frames.get(3).get("type")).isEqualTo(StudioStreamFrames.MESSAGE_NODE_END);
        @SuppressWarnings("unchecked")
        Map<String, Object> endPayload = (Map<String, Object>) frames.get(3).get("payload");
        assertThat(endPayload.get("result")).isEqualTo("ABC");
    }

    @Test
    void cardStream_withIteratorAnswer_emitsPerChunkNotItrGarbage() {
        var node = FlowCardNode.fromConfigs("card", Map.of("template", "{{answer}}"));
        Iterator<String> chunks = List.of("x", "y").iterator();
        Iterator<Object> it =
                node.stream(Map.of("userFields", Map.of("answer", chunks)), mock(NodeSessionApi.class), null);
        List<Map<String, Object>> frames = new ArrayList<>();
        while (it.hasNext()) {
            Object next = it.next();
            if (next instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) m;
                frames.add(frame);
            }
        }
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).get("payload")).isEqualTo(Map.of("response", "x"));
        assertThat(frames.get(1).get("payload")).isEqualTo(Map.of("response", "y"));
        assertThat(String.valueOf(frames)).doesNotContain("Itr@");
    }

    @Test
    void cardInvoke_withIteratorAnswer_rendersJoinedText() {
        var node = FlowCardNode.fromConfigs("card", Map.of("template", "card={{answer}}"));
        Iterator<String> chunks = List.of("x", "y").iterator();
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        node.invoke(
                                Map.of("userFields", Map.of("answer", chunks)),
                                mock(NodeSessionApi.class),
                                null);
        assertThat(String.valueOf(out.get("result"))).isEqualTo("card=xy");
        assertThat(String.valueOf(out.get("result"))).doesNotContain("Itr@");
    }
}
