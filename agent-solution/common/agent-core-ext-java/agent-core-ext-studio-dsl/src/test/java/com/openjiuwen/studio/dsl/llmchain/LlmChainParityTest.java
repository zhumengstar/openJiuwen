/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.testsupport.StubModelContext;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Python {@code llm_chain.py} parity (stub bridge, no network).
 *
 * @since 2026-08-26
 */

class LlmChainParityTest {
    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }
    private static Map<String, Object> baseConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "hyperParameters",
                        Map.of("temperature", 0.1),
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://localhost")));
        conf.put("deployMode", "cloud");
        conf.put(
                "templateContent",
                List.of(Map.of("role", "user", "content", "请回答：{{query}}")));
        conf.put("responseFormat", Map.of("type", "text"));
        conf.put("enableHistory", false);
        conf.put(
                "userFields",
                Map.of("inputs", List.of(), "outputs", List.of(Map.of("id", "raw_output", "type", "string"))));
        return conf;
    }

    @Test
    void invokeFormatsTextOutputAndFlattensUsage() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                AssistantMessage msg = new AssistantMessage("北京是中国的首都");
                UsageMetadata usage = new UsageMetadata();
                usage.setInputTokens(10);
                usage.setOutputTokens(5);
                usage.setTotalTokens(15);
                msg.setUsageMetadata(usage);
                return msg;
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });

        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", baseConf());
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of("query", "中国首都")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("raw_output")).isEqualTo("北京是中国的首都");
        assertThat(out.get("input_tokens")).isEqualTo(10);
        assertThat(out.get("total_tokens")).isEqualTo(15);
    }

    @Test
    void invokeJsonExtractsFields() {
        Map<String, Object> conf = baseConf();
        conf.put("responseFormat", Map.of("type", "json"));
        conf.put(
                "userFields",
                Map.of(
                        "outputs",
                        List.of(
                                Map.of("id", "capital", "type", "string"),
                                Map.of("id", "country", "type", "string"))));

        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage("{\"capital\": \"北京\", \"country\": \"中国\"}");
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });

        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of("query", "首都")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("capital")).isEqualTo("北京");
        assertThat(uf.get("country")).isEqualTo("中国");
    }

    /**
     * M4: Python {@code llm_chain._extract_json} accepts only two shapes — the whole (stripped)
     * text is a JSON object, or one {@code ```} fence wraps one. Prose-wrapped objects and
     * top-level arrays extract nothing (Python {@code None} → every output falls back to raw text).
     */
    @Test
    void jsonExtractionRequiresWholeStringOrFence() {
        assertThat(LlmChainPrompt.strictExtractJson("好的,结果如下:{\"a\":1}")).isEmpty();
        assertThat(LlmChainPrompt.strictExtractJson("[{\"a\":1}]")).isEmpty();
        assertThat(LlmChainPrompt.strictExtractJson("```json {\"a\":1}```")).containsEntry("a", 1);
        assertThat(LlmChainPrompt.strictExtractJson("{\"a\":1}")).containsEntry("a", 1);
    }

    /**
     * I1: "whole text" means trailing content is rejected too. Jackson tolerates trailing tokens by
     * default, so without {@code FAIL_ON_TRAILING_TOKENS} a suffix (prose, a new line of prose, or a
     * second object) would still extract, while Python's {@code json.loads} raises.
     */
    @Test
    void jsonExtractionRejectsTrailingContent() {
        assertThat(LlmChainPrompt.strictExtractJson("{\"a\":1} 好的")).isEmpty();
        assertThat(LlmChainPrompt.strictExtractJson("{\"a\":1}\n好的")).isEmpty();
        assertThat(LlmChainPrompt.strictExtractJson("{\"a\":1},{\"b\":2}")).isEmpty();
        // ... while trailing whitespace is not content
        assertThat(LlmChainPrompt.strictExtractJson("{\"a\":1}\n")).containsEntry("a", 1);
        assertThat(LlmChainPrompt.strictExtractJson("  {\"a\":1}  ")).containsEntry("a", 1);
    }

    @Test
    void stripThinkTagsRemovesLeadingClosedBlocksOnly() {
        assertThat(LlmChainPrompt.stripThinkTags(null)).isNull();
        assertThat(LlmChainPrompt.stripThinkTags("")).isEmpty();
        assertThat(LlmChainPrompt.stripThinkTags("{\"a\":1}")).isEqualTo("{\"a\":1}");
        assertThat(
                        LlmChainPrompt.stripThinkTags(
                                "<think>step1</think>\n{\"name\":\"x\"}"))
                .isEqualTo("{\"name\":\"x\"}");
        // only leading wrappers; keep legitimate <think> after body starts
        assertThat(
                        LlmChainPrompt.stripThinkTags(
                                "<THINK>A</THINK>keep<think>B</think>"))
                .isEqualTo("keep<think>B</think>");
        assertThat(LlmChainPrompt.stripThinkTags("{\"note\":\"<think>x</think>\"}"))
                .isEqualTo("{\"note\":\"<think>x</think>\"}");
        // unclosed: drop open tag; prefer trailing JSON / short intent label over CoT preamble
        assertThat(LlmChainPrompt.stripThinkTags("<think>partial\n{\"a\":1}"))
                .isEqualTo("{\"a\":1}");
        assertThat(LlmChainPrompt.stripThinkTags("<think>首先，用户问数字人民币\n数字人民币"))
                .isEqualTo("数字人民币");
        assertThat(LlmChainPrompt.stripThinkTags("<think>only-one-line"))
                .isEqualTo("only-one-line");
        // <thinking> is not the protocol open tag
        assertThat(LlmChainPrompt.stripThinkTags("<thinking>keep</thinking>"))
                .isEqualTo("<thinking>keep</thinking>");
    }

    /**
     * ISSUE regression: leading {@code <think>} wrapper + JSON must extract as a structured Map.
     */
    @Test
    void jsonExtractionStripsThinkWrapper() {
        Map<String, Object> parsed =
                LlmChainPrompt.strictExtractJson(
                        "<think>仅输出 JSON</think>\n"
                                + "{\"name\":\"张三\",\"account\":\"123\",\"bank\":\"A\","
                                + "\"amount\":\"100\",\"card\":\"C\"}");
        assertThat(parsed)
                .containsEntry("name", "张三")
                .containsEntry("account", "123")
                .containsEntry("bank", "A")
                .containsEntry("amount", "100")
                .containsEntry("card", "C");
    }

    @Test
    void formatResponseStripsThinkBeforeTextAndJsonOutputs() {
        Map<String, Object> textConf = baseConf();
        textConf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "paramExtractionFromModels", "type", "string"))));
        LlmChainConfig textCfg = LlmChainConfig.from("llm1", textConf);
        Map<String, Object> textOut =
                LlmChainPrompt.formatResponse(
                        textCfg,
                        "<think>reason</think>\n{\"k\":1}",
                        "text",
                        null);
        assertThat(textOut.get("paramExtractionFromModels")).isEqualTo("{\"k\":1}");

        Map<String, Object> jsonConf = baseConf();
        jsonConf.put("responseFormat", Map.of("type", "json"));
        jsonConf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(
                                Map.of("id", "capital", "type", "string"),
                                Map.of("id", "country", "type", "string"))));
        LlmChainConfig jsonCfg = LlmChainConfig.from("llm1", jsonConf);
        Map<String, Object> jsonOut =
                LlmChainPrompt.formatResponse(
                        jsonCfg,
                        "<think>x</think>{\"capital\":\"北京\",\"country\":\"中国\"}",
                        "json",
                        null);
        assertThat(jsonOut.get("capital")).isEqualTo("北京");
        assertThat(jsonOut.get("country")).isEqualTo("中国");
    }

    @Test
    void formatResponseFallsBackToReasoningWhenContentIsCotStub() {
        // text responseFormat allows only one user-defined output
        Map<String, Object> conf = baseConf();
        conf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "judgementLLM", "type", "string"))));
        LlmChainConfig cfg = LlmChainConfig.from("llm1", conf);

        // Onsite: content only has CoT preamble; intent label is on reasoning channel (Studio split).
        Map<String, Object> out =
                LlmChainPrompt.formatResponse(
                        cfg,
                        "<think>\n首先，用户",
                        "text",
                        "用户在问数字人民币余额\n数字人民币");
        assertThat(out.get("judgementLLM")).isEqualTo("数字人民币");

        // Usable content must not be overwritten by reasoning.
        Map<String, Object> keep =
                LlmChainPrompt.formatResponse(cfg, "数字人民币", "text", "长推理应被忽略\n闲聊");
        assertThat(keep.get("judgementLLM")).isEqualTo("数字人民币");

        // Both unusable → keep stripped content stub (no invented intent).
        Map<String, Object> stub =
                LlmChainPrompt.formatResponse(cfg, "<think>首先，用户", "text", "首先，还是残片");
        assertThat(stub.get("judgementLLM")).isEqualTo("首先，用户");
    }

    @Test
    void resolveModelAnswerTextPrefersReasoningOverCotStub() {
        assertThat(LlmChainPrompt.isUnusableModelAnswer("首先，用户")).isTrue();
        assertThat(LlmChainPrompt.isUnusableModelAnswer("数字人民币")).isFalse();
        assertThat(
                        LlmChainPrompt.resolveModelAnswerText(
                                "<think>首先，用户", "推理……\n数字人民币"))
                .isEqualTo("数字人民币");
    }

    @Test
    void invokeStripsThinkFromTextUserFields() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(
                        "<think>internal</think>\n{\"city\":\"上海\"}");
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                throw new UnsupportedOperationException();
            }
        });
        Map<String, Object> conf = baseConf();
        conf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(Map.of("id", "query", "type", "string")),
                        "outputs",
                        List.of(Map.of("id", "paramExtractionFromModels", "type", "string"))));
        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        Map<String, Object> out =
                engine.invoke(Map.of("userFields", Map.of("query", "q")), null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("paramExtractionFromModels")).isEqualTo("{\"city\":\"上海\"}");
    }

    /**
     * M4 end-to-end: a prose-wrapped JSON answer is not extracted, so every configured output
     * keeps the raw model text (Python {@code result[output_id] = content}).
     */
    @Test
    void jsonProseWrappedResponseKeepsRawTextInEveryOutput() {
        Map<String, Object> conf = baseConf();
        conf.put("responseFormat", Map.of("type", "json"));
        conf.put(
                "userFields",
                Map.of(
                        "outputs",
                        List.of(
                                Map.of("id", "capital", "type", "string"),
                                Map.of("id", "country", "type", "string"))));
        String raw = "好的,结果如下:{\"capital\": \"北京\", \"country\": \"中国\"}";

        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(raw);
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });

        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of("query", "首都")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf.get("capital")).isEqualTo(raw);
        assertThat(uf.get("country")).isEqualTo(raw);
    }

    @Test
    void undefinedPlaceholderRaises() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
        return new AssistantMessage("x");
    }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });
        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", baseConf());
        assertThatThrownBy(
                        () ->
                                engine.invoke(
                                        Map.of("userFields", Map.of()),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("query");
    }

    @Test
    void truncateHistoryByTurnStartsOnUser() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "u1"),
                Map.of("role", "assistant", "content", "a1"),
                Map.of("role", "user", "content", "u2"),
                Map.of("role", "assistant", "content", "a2"),
                Map.of("role", "user", "content", "u3"));
        List<Map<String, Object>> truncated = LlmChainPrompt.truncateHistoryByTurn(history, 2);
        assertThat(truncated.get(0).get("content")).isEqualTo("u2");
        assertThat(truncated).hasSize(3);
    }

    @Test
    void thinkTagStreamFilterStripsAcrossChunks() {
        ThinkTagStreamFilter filter = new ThinkTagStreamFilter();
        StringBuilder emitted = new StringBuilder();
        emitted.append(filter.push("<thi"));
        emitted.append(filter.push("nk>reason</thi"));
        emitted.append(filter.push("nk>{\"a\":1}"));
        emitted.append(filter.finish());
        assertThat(emitted.toString()).isEqualTo("{\"a\":1}");
    }

    @Test
    void thinkTagStreamFilterUnclosedDropsOpenTag() {
        ThinkTagStreamFilter filter = new ThinkTagStreamFilter();
        String raw = "<think>very long unclosed content tail";
        StringBuilder emitted = new StringBuilder();
        emitted.append(filter.push(raw));
        emitted.append(filter.finish());
        assertThat(emitted.toString()).isEqualTo("very long unclosed content tail");
    }

    @Test
    void thinkTagStreamFilterDoesNotMatchThinkingTag() {
        ThinkTagStreamFilter filter = new ThinkTagStreamFilter();
        String raw = "<thinking>visible</thinking>{\"a\":1}";
        StringBuilder emitted = new StringBuilder();
        emitted.append(filter.push(raw));
        emitted.append(filter.finish());
        assertThat(emitted.toString()).isEqualTo(raw);
    }

    @Test
    void thinkTagStreamFilterDoesNotMatchSelfClosingThink() {
        ThinkTagStreamFilter filter = new ThinkTagStreamFilter();
        String raw = "<think/>hello";
        StringBuilder emitted = new StringBuilder();
        emitted.append(filter.push(raw));
        emitted.append(filter.finish());
        assertThat(emitted.toString()).isEqualTo(raw);
    }

    @Test
    void thinkTagStreamFilterUnclosedAcrossChunksDropsOpenTag() {
        ThinkTagStreamFilter filter = new ThinkTagStreamFilter();
        StringBuilder emitted = new StringBuilder();
        emitted.append(filter.push("<think>part"));
        emitted.append(filter.push("-a"));
        emitted.append(filter.push("-b"));
        emitted.append(filter.finish());
        assertThat(emitted.toString()).isEqualTo("part-a-b");
    }

    @Test
    void streamStripsLeadingThinkWrapperAcrossChunks() {
        // text mode uses real-time stream (json mode short-circuits to invoke).
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage("{\"k\":1}");
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                List<AssistantMessageChunk> chunks = new ArrayList<>();
                chunks.add(chunk("<thi", null));
                chunks.add(chunk("nk>x</thi", null));
                chunks.add(chunk("nk>{\"k\":1}", null));
                return chunks.iterator();
            }
        });
        Map<String, Object> conf = baseConf();
        conf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(Map.of("id", "query", "type", "string")),
                        "outputs",
                        List.of(Map.of("id", "paramExtractionFromModels", "type", "string"))));
        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        Iterator<Object> it =
                engine.stream(Map.of("userFields", Map.of("query", "q")), null, null);
        List<Object> frames = new ArrayList<>();
        it.forEachRemaining(frames::add);
        StringBuilder content = new StringBuilder();
        for (Object frame : frames) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) frame;
            Object ufObj = map.get("userFields");
            if (!(ufObj instanceof Map<?, ?> uf)) {
                continue;
            }
            Object piece = uf.get("paramExtractionFromModels");
            if (piece instanceof String s && !s.isEmpty() && !uf.containsKey("final_output")) {
                content.append(s);
            }
        }
        assertThat(content.toString()).doesNotContain("<think");
        assertThat(content.toString()).contains("{\"k\":1}");
        @SuppressWarnings("unchecked")
        Map<String, Object> streamOut = engine.getStreamOutput();
        @SuppressWarnings("unchecked")
        Map<String, Object> finish = (Map<String, Object>) streamOut.get("userFields");
        assertThat(finish.get("paramExtractionFromModels")).isEqualTo("{\"k\":1}");
    }

    @Test
    void streamRealTimeYieldsChunksThenFinal() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
        return new AssistantMessage("ab");
    }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                List<AssistantMessageChunk> chunks = new ArrayList<>();
                chunks.add(chunk("a", null));
                chunks.add(chunk("b", null));
                return chunks.iterator();
            }
        });

        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", baseConf());
        Iterator<Object> it =
                engine.stream(
                        Map.of("userFields", Map.of("query", "hi")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        List<Object> frames = new ArrayList<>();
        it.forEachRemaining(frames::add);
        assertThat(frames).hasSizeGreaterThanOrEqualTo(3);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) frames.get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) first.get("userFields");
        assertThat(uf.get("raw_output")).isEqualTo("a");
        assertThat(engine.getStreamOutput()).isNotNull();
        assertThat(engine.getStreamOutput().get("status")).isEqualTo("finish");
    }

    @Test
    void thinkingEnabledStreamsReasoningThenContent() {
        Map<String, Object> conf = baseConf();
        Map<String, Object> model = new LinkedHashMap<>(LlmChainConfig.mapOf(conf.get("model")));
        Map<String, Object> hyper = new LinkedHashMap<>(LlmChainConfig.mapOf(model.get("hyperParameters")));
        hyper.put("thinking", Map.of("type", "enabled"));
        model.put("hyperParameters", hyper);
        conf.put("model", model);
        conf.put(
                "userFields",
                Map.of(
                        "outputs",
                        List.of(
                                Map.of("id", "raw_output", "type", "string"),
                                Map.of("id", "reasoning_content", "type", "string"))));

        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage("答案");
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                List<AssistantMessageChunk> chunks = new ArrayList<>();
                AssistantMessageChunk think = new AssistantMessageChunk();
                think.setReasoningContent("思考中");
                think.setContent("");
                chunks.add(think);
                chunks.add(chunk("答", null));
                chunks.add(chunk("案", null));
                return chunks.iterator();
            }
        });

        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        Iterator<Object> it =
                engine.stream(
                        Map.of("userFields", Map.of("query", "q")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        List<Object> frames = new ArrayList<>();
        it.forEachRemaining(frames::add);
        assertThat(frames).isNotEmpty();
        Object last = frames.get(frames.size() - 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> lastMap = (Map<String, Object>) last;
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) lastMap.get("userFields");
        assertThat(uf.get("reasoning_content")).asString().contains("思考");
    }

    @Test
    void enableHistoryInjectsChatHistoryVariable() {
        List<BaseMessage> captured = new ArrayList<>();
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                captured.addAll(messages);
                return new AssistantMessage("ok");
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });

        Map<String, Object> conf = baseConf();
        conf.put("enableHistory", true);
        conf.put(
                "templateContent",
                List.of(Map.of("role", "user", "content", "历史：{{CHAT_HISTORY}}\n问：{{query}}")));

        StubModelContext ctx = new StubModelContext(new UserMessage("上一轮问题"));
        LlmChainEngine engine = StudioEngineTestSupport.createLlmChain("llm1", conf);
        engine.invoke(Map.of("userFields", Map.of("query", "下一轮")), null, ctx);

        assertThat(captured).isNotEmpty();
        String content = String.valueOf(captured.get(captured.size() - 1).getContent());
        assertThat(content).contains("上一轮问题");
        assertThat(content).contains("下一轮");
    }

    @Test
    void enableHistoryAppendsRenderedPromptAfterContextHistory() {
        List<BaseMessage> captured = new ArrayList<>();
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            /**
             * invoke.
             *
             * @param messages messages
             * @return result
             */

            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                captured.addAll(messages);
                return new AssistantMessage("ok");
            }

            /**
             * stream.
             *
             * @param messages messages
             * @return result
             */

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });

        Map<String, Object> conf = baseConf();
        conf.put("enableHistory", true);
        conf.put(
                "templateContent",
                List.of(Map.of("role", "user", "content", "问题：{{query}}")));
        StubModelContext ctx = new StubModelContext(
                new UserMessage("第一轮"),
                new AssistantMessage("第一轮回答"),
                new UserMessage("第二轮"));

        StudioEngineTestSupport.createLlmChain("llm1", conf)
                .invoke(Map.of("userFields", Map.of("query", "当前提问")), null, ctx);

        // Python extension LLM node builds context history + rendered prompt (append), unlike
        // the legacy orchestration stack that replaced the last history entry.
        assertThat(captured).hasSize(4);
        assertThat(captured.get(0).getContentAsString()).isEqualTo("第一轮");
        assertThat(captured.get(1).getContentAsString()).isEqualTo("第一轮回答");
        assertThat(captured.get(2).getContentAsString()).isEqualTo("第二轮");
        assertThat(captured.get(3).getRole()).isEqualTo("user");
        assertThat(captured.get(3).getContentAsString()).isEqualTo("问题：当前提问");
    }

    private static AssistantMessageChunk chunk(String content, String reasoning) {
        AssistantMessageChunk c = new AssistantMessageChunk();
        c.setContent(content);
        c.setFinishReason("null");
        if (reasoning != null) {
            c.setReasoningContent(reasoning);
        }
        return c;
    }
}
