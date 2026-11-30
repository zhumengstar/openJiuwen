/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M6 parity — Message 模板分段逐帧（Python {@code Message.invoke} / {@code Message.stream}）。
 *
 * <p>Oracle: {@code jiuwen/extension/workflow_node/flow_message.py:310-334}（invoke）与
 * {@code :418-487}（stream）都通过 {@code TemplateProcessor.render_stream}
 * （{@code openjiuwen/core/workflow/components/flow/end_comp.py:356-441}）取帧：模板按
 * {@code {{var}}} 切成"静态文本段 / 变量段"交替序列，**每个静态段一帧、每个变量值一帧**；
 * 变量值是生成器时逐 chunk 一帧。{@code Message} 对每帧再跑一次 {@code _extract_stream_piece}
 * （{@code flow_message.py:421}），帧号 {@code index} 由 render_stream 自增，
 * {@code message_end} 的 {@code index = frame_count}（{@code flow_message.py:477}）。
 *
 * <p>模板 {@code 尊敬的{{name}},{{amount}}} + name=张三 + amount=100 → 4 帧
 * （"尊敬的" / "张三" / "," / "100"），message_end index = 4。
 *
 * <p>M31 裁决（task-4）在分段语义下同样成立：变量缺失或值为 null 时，该段保留原始占位符字面量
 * （与 {@code TemplateRenderer.render} 的整串渲染一致，保证各帧拼接 == 最终 result）。
 */
class FlowMessageSegmentedStreamTest {
    private static FlowMessageEngine engine(String template) {
        return new FlowMessageEngine("msg1", FlowMessageConfig.fromNodeConfigs(Map.of("template", template)));
    }

    /**
     * 录制 session 写出的 CustomSchema 帧（引擎写帧不抛异常即可，mock 无需其它桩）。
     *
     * @param session 被录制的 session
     * @return 写出的帧列表
     */
    private static List<Map<String, Object>> capture(NodeSessionApi session) {
        List<Map<String, Object>> written = new ArrayList<>();
        doAnswer(inv -> {
                    written.add(inv.getArgument(0));
                    return null;
                })
                .when(session)
                .writeCustomStream(any());
        return written;
    }

    private static List<Map<String, Object>> ofType(List<Map<String, Object>> frames, String type) {
        return frames.stream().filter(f -> type.equals(f.get("type"))).toList();
    }

    private static List<Object> values(List<Map<String, Object>> frames, String key) {
        return frames.stream().map(f -> f.get(key)).toList();
    }

    private static List<String> pieces(List<Map<String, Object>> partialFrames) {
        return partialFrames.stream()
                .map(f -> String.valueOf(((Map<?, ?>) f.get("data")).get("answer")))
                .toList();
    }

    private static List<Map<String, Object>> drain(Iterator<Object> frames) {
        List<Map<String, Object>> out = new ArrayList<>();
        while (frames.hasNext()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> frame = (Map<String, Object>) frames.next();
            out.add(frame);
        }
        return out;
    }

    private static List<Object> payloads(List<Map<String, Object>> frames, String key) {
        return frames.stream()
                .map(f -> (Object) ((Map<?, ?>) f.get("payload")).get(key))
                .toList();
    }

    // --- ① invoke: 静态段/变量段各一帧，message_end index = 帧数 ---

    @Test
    void invokeEmitsOnePartialPerSegmentWithEndIndexEqualsFrameCount() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("尊敬的{{name}},{{amount}}")
                .invoke(Map.of("userFields", Map.of("name", "张三", "amount", 100)), session);

        assertThat(out.get("result")).isEqualTo("尊敬的张三,100");
        List<Map<String, Object>> partials = ofType(written, StudioStreamFrames.PARTIAL_CONTENT);
        assertThat(partials).hasSize(4);
        assertThat(values(partials, "index")).containsExactly(0, 1, 2, 3);
        assertThat(pieces(partials)).containsExactly("尊敬的", "张三", ",", "100");
        // 帧拼接必须等于最终 result（流式 UI 拼接 == end 帧答案）
        assertThat(String.join("", pieces(partials))).isEqualTo(out.get("result"));

        List<Map<String, Object>> ends = ofType(written, StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(ends).hasSize(1);
        assertThat(ends.get(0).get("index")).isEqualTo(4);
        @SuppressWarnings("unchecked")
        Map<String, Object> endData = (Map<String, Object>) ends.get(0).get("data");
        assertThat(endData.get("result")).isEqualTo("尊敬的张三,100");
        assertThat(endData.get("answer")).isEqualTo("尊敬的张三,100");
        assertThat(endData.get("origin_answer")).isEqualTo("尊敬的张三,100");
        // partial 帧全部先于 end 帧写出
        assertThat(values(written, "type").indexOf(StudioStreamFrames.MESSAGE_NODE_END)).isEqualTo(4);
    }

    @Test
    void invokeStaticOnlyTemplateEmitsSinglePartial() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("固定句").invoke(Map.of("userFields", Map.of()), session);

        assertThat(out.get("result")).isEqualTo("固定句");
        List<Map<String, Object>> partials = ofType(written, StudioStreamFrames.PARTIAL_CONTENT);
        assertThat(pieces(partials)).containsExactly("固定句");
        assertThat(ofType(written, StudioStreamFrames.MESSAGE_NODE_END).get(0).get("index")).isEqualTo(1);
    }

    // --- ③ dict 变量按 M31 提取后的值成帧 ---

    @Test
    void invokeRendersExtractedFieldOfDictVariable() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("回答：{{resp}}")
                .invoke(Map.of("userFields", Map.of("resp", Map.of("answer", "hello"))), session);

        assertThat(out.get("result")).isEqualTo("回答：hello");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT)))
                .containsExactly("回答：", "hello");
    }

    @Test
    void invokeUnwrapsUserFieldsContainerInsideDictVariable() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("{{resp}}")
                .invoke(
                        Map.of(
                                "userFields",
                                Map.of(
                                        "resp",
                                        Map.of(
                                                "userFields",
                                                Map.of("raw_output", "原始输出", "answer", "答复")))),
                        session);

        // _extract_stream_piece: userFields.raw_output 优先于 answer
        assertThat(out.get("result")).isEqualTo("原始输出");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT))).containsExactly("原始输出");
    }

    // --- M31 裁决（PR#756 评审后）在分段语义下的落地：缺失/None 段保留 oracle 改写后的 $name 形态 ---

    @Test
    void missingVariableKeepsLiteralPlaceholderSegment() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("尊敬的{{name}}").invoke(Map.of("userFields", Map.of()), session);

        assertThat(out.get("result")).isEqualTo("尊敬的$name");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT)))
                .containsExactly("尊敬的", "$name");
        assertThat(ofType(written, StudioStreamFrames.MESSAGE_NODE_END).get(0).get("index")).isEqualTo(2);
    }

    @Test
    void nullValuedVariableKeepsLiteralPlaceholderSegment() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out = engine("尊敬的{{name}}")
                .invoke(Map.of("userFields", Collections.singletonMap("name", null)), session);

        assertThat(out.get("result")).isEqualTo("尊敬的$name");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT)))
                .containsExactly("尊敬的", "$name");
    }

    // --- ② stream: 迭代器变量逐 chunk 转发 ---

    @Test
    void streamForwardsIteratorChunksOneFramePerChunk() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        List<Map<String, Object>> frames = drain(engine("开始{{body}}结束")
                .stream(
                        Map.of("userFields", Map.of("body", List.of("a", "b", "c").iterator())),
                        session));

        // 2 个静态段 + 3 个 chunk + message_end
        assertThat(frames).hasSize(6);
        assertThat(values(frames, "index")).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(values(frames, "type"))
                .containsExactly(
                        FlowMessageEngine.MESSAGE_NODE_STREAM,
                        FlowMessageEngine.MESSAGE_NODE_STREAM,
                        FlowMessageEngine.MESSAGE_NODE_STREAM,
                        FlowMessageEngine.MESSAGE_NODE_STREAM,
                        FlowMessageEngine.MESSAGE_NODE_STREAM,
                        StudioStreamFrames.MESSAGE_NODE_END);
        assertThat(payloads(frames, "result")).containsExactly("开始", "a", "b", "c", "结束", "开始abc结束");

        // 每帧同步抛一份同内容 CustomSchema（flow_message.py:433-447）
        List<Map<String, Object>> partials = ofType(written, StudioStreamFrames.PARTIAL_CONTENT);
        assertThat(values(partials, "index")).containsExactly(0, 1, 2, 3, 4);
        assertThat(pieces(partials)).containsExactly("开始", "a", "b", "c", "结束");
        assertThat(ofType(written, StudioStreamFrames.MESSAGE_NODE_END).get(0).get("index")).isEqualTo(5);
    }

    @Test
    void streamExtractsDisplayFieldPerIteratorChunk() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Iterator<Object> chunks = List.<Object>of(
                        Map.of("answer", "a"),
                        Map.of("userFields", Map.of("raw_output", "b")))
                .iterator();
        List<Map<String, Object>> frames = drain(
                engine("{{body}}").stream(Map.of("userFields", Map.of("body", chunks)), session));

        assertThat(payloads(frames, "result")).containsExactly("a", "b", "ab");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT))).containsExactly("a", "b");
    }

    @Test
    void streamEmptyIteratorVariableContributesNoFrame() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        List<Map<String, Object>> frames = drain(engine("开始{{body}}结束")
                .stream(
                        Map.of("userFields", Map.of("body", Collections.emptyIterator())),
                        session));

        assertThat(payloads(frames, "result")).containsExactly("开始", "结束", "开始结束");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT))).containsExactly("开始", "结束");
    }

    @Test
    void streamKeepsDollarPlaceholderSegmentation() {
        // Java 侧扩展：${x} 与 {{x}} 同为变量段（oracle 只切 {{}}，见 TemplateRenderer.renderSegments）
        NodeSessionApi session = mock(NodeSessionApi.class);
        List<Map<String, Object>> written = capture(session);

        Map<String, Object> out =
                engine("A${x}B{{y}}").invoke(new LinkedHashMap<>(Map.of("x", "1", "y", "2")), session);

        assertThat(out.get("result")).isEqualTo("A1B2");
        assertThat(pieces(ofType(written, StudioStreamFrames.PARTIAL_CONTENT))).containsExactly("A1B", "2");
    }

    @Test
    void segmentPiecesJoinToTheFullRender() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", "张三");
        fields.put("amount", 100);
        fields.put("ok", true);
        fields.put("resp", Map.of("answer", "hello"));
        for (String template : List.of(
                "尊敬的{{name}},{{amount}}",
                "{{name}}",
                "无占位符",
                "{{ok}}",
                "{{resp}}",
                "A${name}B{{amount}}",
                "{{missing}}x{{name}}",
                "{{name}}重复{{name}}",
                "{{name")) {
            assertThat(String.join("", TemplateRenderer.renderSegments(template, fields)))
                    .as("segments of %s must join back to render()", template)
                    .isEqualTo(TemplateRenderer.render(template, fields));
        }
    }
}
