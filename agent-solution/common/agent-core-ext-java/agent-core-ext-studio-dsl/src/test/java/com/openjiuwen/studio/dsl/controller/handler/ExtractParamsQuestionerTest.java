/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * {@link ExtractParamsQuestioner} rule-based question construction and LLM-response parsing
 * against the Python oracle {@code atomic_skills/extract_params.py}.
 *
 * @since 0.1.1
 */
class ExtractParamsQuestionerTest {
    private static ControllerConfig config() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        return config;
    }

    @Test
    void allParamsExtractedYieldsEmptyQuestion() {
        ContextManager cm = new ContextManager(config());
        ExtractParamsQuestioner questioner = new ExtractParamsQuestioner(
                (system, user) -> "{\"card_no\": \"622202020202\"}", cm);

        ExtractParamsQuestioner.ExtractResult result =
                questioner.invoke("task-1", "wf-a", Map.of("card_no", "银行卡号"));

        assertThat(result.allExtracted()).isTrue();
        assertThat(result.extractedKeyFields()).containsEntry("card_no", "622202020202");
    }

    @Test
    void unextractedParamsProduceRuleQuestion() {
        ContextManager cm = new ContextManager(config());
        ExtractParamsQuestioner questioner = new ExtractParamsQuestioner(
                (system, user) -> "{}", cm);

        ExtractParamsQuestioner.ExtractResult result =
                questioner.invoke("task-1", "wf-a", Map.of("card_no", "银行卡号"));

        assertThat(result.allExtracted()).isFalse();
        assertThat(result.question()).contains("card_no");
        assertThat(result.question()).contains("银行卡号");
    }

    @Test
    void llmResponseNoneValuesAreDropped() {
        Map<String, Object> parsed = ExtractParamsQuestioner.parseLlmResponse(
                "{\"card_no\": \"NONE\", \"name\": \"张三\"}");
        assertThat(parsed).containsEntry("name", "张三");
        assertThat(parsed).doesNotContainKey("card_no");
    }

    @Test
    void llmResponseMarkdownBlockParsed() {
        Map<String, Object> parsed = ExtractParamsQuestioner.parseLlmResponse(
                "```json\n{\"card_no\": \"6222\"}\n```");
        assertThat(parsed).containsEntry("card_no", "6222");
    }

    @Test
    void parsesValuesContainingCommasAndNestedStructures() {
        // 值含逗号:朴素逗号切分会截断,oracle literal_eval 保留
        Map<String, Object> parsed = ExtractParamsQuestioner.parseLlmResponse(
                "{\"city\": \"北京, 上海\"}");
        assertThat(parsed).containsEntry("city", "北京, 上海");

        // markdown 围栏剥离
        Map<String, Object> fenced = ExtractParamsQuestioner.parseLlmResponse(
                "```json\n{\"city\": \"北京\"}\n```");
        assertThat(fenced).containsEntry("city", "北京");

        // Python 字面量拼写(None/True)与 null/true 混排
        Map<String, Object> py = ExtractParamsQuestioner.parseLlmResponse(
                "{'a': 'x', 'b': None, 'c': true}");
        assertThat(py).containsEntry("a", "x").containsEntry("c", true);
        assertThat(py).doesNotContainKey("b"); // None 值丢弃

        // 空串值丢弃(oracle str(v) 真值过滤)
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"e\": \"\"}")).doesNotContainKey("e");
        // "NONE" 忽略大小写丢弃
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"n\": \"NONE\"}")).doesNotContainKey("n");

        // 解析失败 → 空 map(oracle 回落 {})
        assertThat(ExtractParamsQuestioner.parseLlmResponse("not a dict")).isEmpty();
    }

    @Test
    void quotedPythonKeywordSpellingsAreKeptVerbatim() {
        // 引号内的 "True" 是值不是字面量关键字(oracle literal_eval 保留原值)
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"ok\": \"True\"}"))
                .containsEntry("ok", "True");

        // 引号内的 "None of them" 原样保留(旧实现会改写成 "null of them")
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"note\": \"None of them\"}"))
                .containsEntry("note", "None of them");

        // 引号内 "None" 经 _is_not_none 过滤丢弃(oracle:"NONE" 忽略大小写,与本条一致)
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"note\": \"None\"}"))
                .doesNotContainKey("note");
    }

    @Test
    void normalizesBareJsonKeywordsBeforeLiteralEval() {
        // 纯 JSON 关键字(null/true/false)按 oracle 前置词替换后 literal_eval;0 值保留(str(0) 真值)
        Map<String, Object> parsed = ExtractParamsQuestioner.parseLlmResponse(
                "{\"a\": null, \"b\": true, \"c\": false, \"d\": 0}");
        assertThat(parsed).containsEntry("b", true).containsEntry("c", false).containsEntry("d", 0);
        assertThat(parsed).doesNotContainKey("a");

        // 引号内的 "null"/"true" 是值不是关键字(oracle 朴素替换会误伤,此处保留原值)
        assertThat(ExtractParamsQuestioner.parseLlmResponse("{\"note\": \"null or true\"}"))
                .containsEntry("note", "null or true");
    }

    @Test
    void questionerStateAccumulatesAcrossCalls() {
        ContextManager cm = new ContextManager(config());
        ExtractParamsQuestioner questioner = new ExtractParamsQuestioner(
                (system, user) -> "{}", cm);

        ExtractParamsQuestioner.ExtractResult first =
                questioner.invoke("task-1", "wf-a", Map.of("card_no", "银行卡号"));
        assertThat(first.allExtracted()).isFalse();

        // second round: LLM now extracts the field from the accumulated context
        ExtractParamsQuestioner second = new ExtractParamsQuestioner(
                (system, user) -> "{\"card_no\": \"6222\"}", cm);
        ExtractParamsQuestioner.ExtractResult secondResult =
                second.invoke("task-1", "wf-a", Map.of("card_no", "银行卡号"));

        assertThat(secondResult.allExtracted()).isTrue();
        assertThat(secondResult.extractedKeyFields()).containsEntry("card_no", "6222");
    }
}
