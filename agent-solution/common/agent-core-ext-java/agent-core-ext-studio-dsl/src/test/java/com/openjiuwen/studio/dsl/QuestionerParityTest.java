/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.questioner.QuestionerConfig;
import com.openjiuwen.studio.dsl.questioner.QuestionerEngine;
import com.openjiuwen.studio.dsl.questioner.QuestionerField;
import com.openjiuwen.studio.dsl.questioner.QuestionerState;
import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.FormatAction;
import com.openjiuwen.studio.dsl.rails.RailsRegistry;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P3 Questioner + rails parity tests.
 *
 * @since 2026-08-25
 */

class QuestionerParityTest {
    @Test
    void rails_length_and_range() {
        Map<String, Object> railsConfig = Map.of(
                "rails",
                Map.of(
                        "execution",
                        List.of(
                                Map.of("action", "length_limit_validate"),
                                Map.of("action", "number_range_validate"))),
                "actions_config",
                List.of(
                        Map.of("action", "length_limit_validate", "action_extra_args", Map.of("name", 5)),
                        Map.of(
                                "action",
                                "number_range_validate",
                                "action_extra_args",
                                Map.of("age", List.of(0, 120)))));
        Map<String, Object> args = new HashMap<>();
        args.put("name", "abcdef");
        args.put("age", 30);
        Map<String, Object> out = RailsRegistry.executeRails(railsConfig, Map.of("arguments", args, "user_input", ""));
        // #406 M17 / L1#37 (base.py:77-95): each action returns a fresh dict carrying only
        // its own extra_args keys. "name" is DROPPED by the second action (key
        // absent); "age" is covered by the range action but its value was dropped
        // by the previous length action, so it validates to null (key present).
        assertThat(out).doesNotContainKey("name");
        assertThat(out.get("age")).isNull();
    }

    @Test
    void rails_action_dropsUncoveredFields() {
        // #406 M17 — Python base.py actions build their output from extra_args
        // keys only; fields not covered by the action vanish. Pinned for all
        // three preserve-loop removals: ValidateAction base, EnumLegality
        // override, FormatAction base.
        Map<String, Object> railsConfig = Map.of(
                "rails",
                Map.of("execution", List.of(Map.of("action", "length_limit_validate"))),
                "actions_config",
                List.of(Map.of("action", "length_limit_validate", "action_extra_args", Map.of("a", 5))));
        Map<String, Object> out = RailsRegistry.executeRails(
                railsConfig,
                Map.of("arguments", Map.of("a", "ok", "b", "uncovered"), "user_input", ""));
        assertThat(out).containsKey("a");
        assertThat(out).doesNotContainKey("b");

        Map<String, Object> enumConfig = Map.of(
                "rails",
                Map.of("execution", List.of(Map.of("action", "enum_legality_validate"))),
                "actions_config",
                List.of(Map.of(
                        "action",
                        "enum_legality_validate",
                        "action_extra_args",
                        Map.of("city", List.of("上海", "北京")))));
        Map<String, Object> enumOut = RailsRegistry.executeRails(
                enumConfig,
                Map.of("arguments", Map.of("city", "上海", "other", "uncovered"), "user_input", "我在上海"));
        assertThat(enumOut).containsKey("city");
        assertThat(enumOut).doesNotContainKey("other");

        // FormatAction base has no registered subclass that inherits execute
        // (parse_time overrides it to iterate all args), so pin it directly.
        FormatAction formatter = new FormatAction(new ActionConfig(Map.of("a", "fmt"))) {
            @Override
            protected Object formatField(String fieldName, Object value) {
                return value;
            }
        };
        @SuppressWarnings("unchecked")
        Map<String, Object> fmtArgs = (Map<String, Object>) formatter
                .execute(Map.of("arguments", Map.of("a", "v", "b", "uncovered")))
                .get("arguments");
        assertThat(fmtArgs).containsKey("a");
        assertThat(fmtArgs).doesNotContainKey("b");
    }

    @Test
    void rails_enum_requires_substring_in_user_input() {
        Map<String, Object> railsConfig = Map.of(
                "rails",
                Map.of("execution", List.of(Map.of("action", "enum_legality_validate"))),
                "actions_config",
                List.of(Map.of(
                        "action",
                        "enum_legality_validate",
                        "action_extra_args",
                        Map.of("city", List.of("上海", "北京")))));
        Map<String, Object> ok = RailsRegistry.executeRails(
                railsConfig, Map.of("arguments", Map.of("city", "上海"), "user_input", "我在上海"));
        assertThat(ok.get("city")).isEqualTo("上海");
        Map<String, Object> bad = RailsRegistry.executeRails(
                railsConfig, Map.of("arguments", Map.of("city", "上海"), "user_input", "我在南京"));
        assertThat(bad.get("city")).isNull();
    }

    @Test
    void rails_phone_format() {
        Map<String, Object> railsConfig = Map.of(
                "rails",
                Map.of("execution", List.of(Map.of("action", "common_data_format_check"))),
                "actions_config",
                List.of(Map.of(
                        "action",
                        "common_data_format_check",
                        "action_extra_args",
                        Map.of("mobile", "phone"))));
        Map<String, Object> ok = RailsRegistry.executeRails(
                railsConfig, Map.of("arguments", Map.of("mobile", "13812345678"), "user_input", ""));
        assertThat(ok.get("mobile")).isEqualTo("13812345678");
        Map<String, Object> bad = RailsRegistry.executeRails(
                railsConfig, Map.of("arguments", Map.of("mobile", "123"), "user_input", ""));
        assertThat(bad.get("mobile")).isNull();
    }

    @Test
    void questionContent_first_invoke_requires_input() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "questionContent", "你好{{name}}", "extractFieldsFromResponse", false));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        Map<String, Object> out = engine.invoke(Map.of("userFields", Map.of("name", "Kayla")), null);
        assertThat(out.get("question")).isEqualTo("你好Kayla");
        assertThat(out.get("questionerState")).isEqualTo("INPUT_REQUIRED");
        assertThat(out.get("hangState")).isEqualTo("INPUT_REQUIRED");
    }

    @Test
    void questionContent_resume_with_debug_flag() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "questionContent", "你叫什么名字？", "extractFieldsFromResponse", false));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        QuestionerState saved = new QuestionerState();
        saved.setStatus(QuestionerState.USER_INTERACT);
        saved.setQuestion("你叫什么名字？");
        Map<String, Object> in = new HashMap<>();
        in.put("query", "张三");
        in.put("__single_debug_recovery__", true);
        in.put(QuestionerState.KEY, saved.toMap());
        Map<String, Object> out = engine.invoke(in, null);
        assertThat(out.get("USER_RESPONSE")).isEqualTo("张三");
        assertThat(out.get("QUESTION")).isEqualTo("你叫什么名字？");
        assertThat(out.get("questionerState")).isEqualTo("answered");
    }

    @Test
    void extract_single_field_with_mock_and_rails() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(Map.of("fieldName", "city", "type", "string", "cnFieldName", "城市", "required", true)),
                "mockExtractedFields",
                Map.of("city", "上海"),
                "railsConfig",
                Map.of(
                        "rails",
                        Map.of("execution", List.of(Map.of("action", "enum_legality_validate"))),
                        "actions_config",
                        List.of(Map.of(
                                "action",
                                "enum_legality_validate",
                                "action_extra_args",
                                Map.of("city", List.of("上海", "北京")))))));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        // user_input must contain 上海 for enum rail
        Map<String, Object> out = engine.invoke(Map.of("query", "我在上海出差"), null);
        assertThat(out.get("city")).isEqualTo("上海");
        assertThat(out.get("questionerState")).isEqualTo("answered");
    }

    @Test
    void questionerField_requiredDefaultsFalseWhenOmitted() {
        QuestionerField field = QuestionerField.fromMap(Map.of("fieldName", "city", "type", "string"));
        assertThat(field.required()).isFalse();
    }

    @Test
    void extractWithoutModel_throws() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(Map.of("fieldName", "city", "type", "string", "required", true))));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        assertThatThrownBy(() -> engine.invoke(Map.of("query", "上海"), null))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("failed to invoke llm for extraction");
    }

    @Test
    void missing_question_and_fields_fails() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of("extractFieldsFromResponse", false));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        assertThatThrownBy(() -> engine.invoke(Map.of(), null))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("question_content");
    }

    @Test
    void handler_wired_through_registry() {
        ComponentExecutable exec = FlowQuestionerNode.fromConfigs("q1", Map.of("questionContent", "请输入",
                "extractFieldsFromResponse", false));
        assertThatThrownBy(() -> exec.invoke(
                Map.of("userFields", Map.of()),
                TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(GraphInterrupt.class);
    }

    // ------------------------------------------------------------------
    // #406 M16+M17 — multi-round state management parity with Python
    // questioner.py: _apply_rails (1305-1359), _update_state_of_key_fields
    // (1403-1406), _check_if_continue_ask max_response branch (1445-1455)
    // and end-state failed-field "" output (1474-1482).
    // ------------------------------------------------------------------

    private static QuestionerConfig lengthRailsConfig(
            Map<String, Object> mockFields, Map<String, Object> extraArgs) {
        return QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(
                        Map.of("fieldName", "city", "cnFieldName", "城市", "type", "string", "required", true),
                        Map.of("fieldName", "note", "cnFieldName", "备注", "type", "string", "required", true)),
                "maxResponse",
                3,
                "mockExtractedFields",
                mockFields,
                "railsConfig",
                Map.of(
                        "rails",
                        Map.of("execution", List.of(Map.of("action", "length_limit_validate"))),
                        "actions_config",
                        List.of(Map.of(
                                "action",
                                "length_limit_validate",
                                "action_extra_args",
                                extraArgs)))));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> hangStateOf(Map<String, Object> hangOut) {
        return (Map<String, Object>) hangOut.get("_state");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resumeInput(String query, Map<String, Object> stateMap) {
        Map<String, Object> in = new HashMap<>();
        in.put("query", query);
        in.put("__single_debug_recovery__", true);
        in.put(QuestionerState.KEY, stateMap);
        return in;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> failedOf(Map<String, Object> stateMap) {
        return (Set<String>) stateMap.get("fields_check_failed");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractedOf(Map<String, Object> stateMap) {
        return (Map<String, Object>) stateMap.get("extracted_key_fields");
    }

    /**
     * M16 group 1 — historical truthy value survives a later round's rails
     * failure; final output emits "" for the failed field (key present).
     */
    @Test
    void m16_railsFailureKeepsHistoricalValue_thenEndOutputsEmptyString() {
        // rail covers city only; note is asked for but never answered
        QuestionerConfig cfg = lengthRailsConfig(Map.of("city", "沪"), Map.of("city", 5));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);

        // R1: city="沪" passes the length rail → hang asking for note
        Map<String, Object> r1 = engine.invoke(Map.of("query", "城市是沪"), null);
        assertThat(r1.get("hangState")).isEqualTo("INPUT_REQUIRED");
        Map<String, Object> st1 = hangStateOf(r1);
        assertThat(extractedOf(st1)).containsEntry("city", "沪");

        // R2: user supplies an over-long city → rail nulls the CURRENT round only;
        // state must keep "沪" (questioner.py:1403-1406 只增不减)
        QuestionerEngine round2 =
                new QuestionerEngine("q1", lengthRailsConfig(Map.of("city", "超级超级超级长的名字"), Map.of("city", 5)));
        Map<String, Object> r2 = round2.invoke(resumeInput("城市是超级超级超级长的名字", st1), null);
        assertThat(r2.get("hangState")).isEqualTo("INPUT_REQUIRED");
        Map<String, Object> st2 = hangStateOf(r2);
        assertThat(extractedOf(st2)).containsEntry("city", "沪");
        assertThat(failedOf(st2)).contains("city");

        // R3: response_num at max → end; failed field outputs "" (questioner.py:1474-1482)
        Map<String, Object> st3 = new HashMap<>(st2);
        st3.put("response_num", 3);
        QuestionerEngine round3 =
                new QuestionerEngine("q1", lengthRailsConfig(Map.of("city", "还是超级超级超级长"), Map.of("city", 5)));
        Map<String, Object> out = round3.invoke(resumeInput("城市还是超级超级超级长", st3), null);
        assertThat(out.get("questionerState")).isEqualTo("answered");
        assertThat(out).containsEntry("city", "");
        // note was never truthy-extracted → absent key, like the oracle end map
        assertThat(out).doesNotContainKey("note");
    }

    /**
     * M17 — a field not covered by any rails action disappears from the action
     * output, is judged failed, and is re-asked.
     */
    @Test
    void m17_uncoveredFieldMarkedFailedAndReasked() {
        // rail covers dept only; extracted seat is uncovered → judged failed
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(
                        Map.of("fieldName", "dept", "cnFieldName", "部门", "type", "string", "required", true),
                        Map.of("fieldName", "seat", "cnFieldName", "座位", "type", "string", "required", true)),
                "mockExtractedFields",
                Map.of("dept", "研发部", "seat", "靠窗"),
                "railsConfig",
                Map.of(
                        "rails",
                        Map.of("execution", List.of(Map.of("action", "length_limit_validate"))),
                        "actions_config",
                        List.of(Map.of(
                                "action",
                                "length_limit_validate",
                                "action_extra_args",
                                Map.of("dept", 10))))));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        Map<String, Object> r1 = engine.invoke(Map.of("query", "研发部 靠窗"), null);
        // uncovered seat is dropped by the action → fields_check_failed={seat} → re-ask
        assertThat(r1.get("hangState")).isEqualTo("INPUT_REQUIRED");
        Map<String, Object> st1 = hangStateOf(r1);
        assertThat(extractedOf(st1)).containsEntry("dept", "研发部").doesNotContainKey("seat");
        assertThat(failedOf(st1)).contains("seat");
        assertThat(String.valueOf(r1.get("question"))).contains("座位");
    }

    /**
     * M16 group 3 — reaching max_response keeps the failed-field set, so the
     * end output still emits "" for the failed field.
     */
    @Test
    void m16_maxResponseKeepsFailedFields_endOutputsEmptyString() {
        // rail covers both fields this time
        QuestionerEngine round1 = new QuestionerEngine(
                "q1", lengthRailsConfig(Map.of("city", "沪"), Map.of("city", 5, "note", 100)));
        Map<String, Object> r1 = round1.invoke(Map.of("query", "城市是沪"), null);
        assertThat(r1.get("hangState")).isEqualTo("INPUT_REQUIRED");

        // R2 at max_response: city fails the rail, note passes
        Map<String, Object> st2 = hangStateOf(r1);
        st2.put("response_num", 3);
        QuestionerEngine round2 = new QuestionerEngine(
                "q1",
                lengthRailsConfig(
                        Map.of("city", "超级超级超级长的名字", "note", "备注"),
                        Map.of("city", 5, "note", 100)));
        Map<String, Object> out = round2.invoke(resumeInput("城市是超级超级超级长的名字，备注一下", st2), null);
        assertThat(out.get("questionerState")).isEqualTo("answered");
        // failed set is NOT cleared at max_response → city emits "", note keeps its value
        assertThat(out).containsEntry("city", "");
        assertThat(out).containsEntry("note", "备注");
    }

    /**
     * M16 group 4 — needExtractFields must not count null-valued state keys.
     */
    @Test
    void m16_needExtractFields_ignoresNullValuedStateKeys() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(
                        Map.of("fieldName", "a", "type", "string", "required", true),
                        Map.of("fieldName", "b", "type", "string", "required", true))));
        QuestionerState state = new QuestionerState();
        state.extractedFields().put("a", "x");
        state.extractedFields().put("b", null);
        assertThat(cfg.needExtractFields(state)).isTrue();
        state.extractedFields().put("b", "y");
        assertThat(cfg.needExtractFields(state)).isFalse();
    }

    /**
     * M16 group 4 (engine level) — a null-valued state key must not make the
     * questionContent early-end path skip extraction.
     */
    @Test
    void m16_nullValuedStateKey_doesNotEndExtractionEarly() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "questionContent", "请补充信息",
                "extractFieldsFromResponse", true,
                "fieldNames",
                List.of(
                        Map.of("fieldName", "a", "type", "string", "required", true),
                        Map.of("fieldName", "b", "type", "string", "required", true)),
                "mockExtractedFields", Map.of("a", "x", "b", "y")));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        QuestionerState saved = new QuestionerState();
        saved.setStatus(QuestionerState.USER_INTERACT);
        saved.setQuestion("请补充信息");
        saved.extractedFields().put("a", "x");
        saved.extractedFields().put("b", null);
        Map<String, Object> out = engine.invoke(resumeInput("补充b为y", saved.toMap()), null);
        // old behavior: b counted as extracted → early end without filling b
        assertThat(out).containsEntry("b", "y");
        assertThat(out.get("questionerState")).isEqualTo("answered");
    }

    /**
     * Fix round 1 (Finding 1) — a keyField with a defaultValue that is not
     * covered by any rails action must NOT be dropped by M17: oracle applies
     * _update_param_default_value AFTER rails (questioner.py:1408-1416) and the
     * default enters state via _update_state_of_key_fields (:993-994/:1003-1004),
     * so the field is neither re-asked nor lost from the end output.
     * Required-field form, multi-round (default must survive later rounds too).
     */
    @Test
    void m16_defaultValueField_notDroppedByRails_requiredNoReask() {
        // rails cover a/c only; required b carries default "dv" and is never extracted
        QuestionerEngine round1 =
                new QuestionerEngine("q1", defaultsRailsConfig(Map.of("a", "x"), true));
        Map<String, Object> hang = round1.invoke(Map.of("query", "甲是x"), null);
        // only c is still missing — the defaulted b must NOT be asked
        assertThat(hang.get("hangState")).isEqualTo("INPUT_REQUIRED");
        Map<String, Object> st1 = hangStateOf(hang);
        assertThat(extractedOf(st1)).containsEntry("a", "x").containsEntry("b", "dv");
        assertThat(failedOf(st1)).isEmpty();
        assertThat(String.valueOf(hang.get("question"))).contains("丙").doesNotContain("乙");

        // R2: c provided → all satisfied; b's default survives (not re-fed to rails)
        QuestionerEngine round2 =
                new QuestionerEngine("q1", defaultsRailsConfig(Map.of("a", "x", "c", "z"), true));
        Map<String, Object> out = round2.invoke(resumeInput("丙是z", st1), null);
        assertThat(out.get("questionerState")).isEqualTo("answered");
        assertThat(out).containsEntry("a", "x").containsEntry("b", "dv").containsEntry("c", "z");
    }

    /**
     * Fix round 1 (Finding 1) — optional-field form: the default value reaches
     * the end output even though no rails action covers the field.
     */
    @Test
    void m16_defaultValueField_notDroppedByRails_optionalKeptInOutput() {
        QuestionerEngine engine =
                new QuestionerEngine("q1", defaultsRailsConfig(Map.of("a", "x", "c", "z"), false));
        Map<String, Object> out = engine.invoke(Map.of("query", "甲是x 丙是z"), null);
        assertThat(out.get("questionerState")).isEqualTo("answered");
        assertThat(out).containsEntry("a", "x").containsEntry("b", "dv").containsEntry("c", "z");
    }

    private static QuestionerConfig defaultsRailsConfig(Map<String, Object> mockFields, boolean bRequired) {
        Map<String, Object> bField = new HashMap<>();
        bField.put("fieldName", "b");
        bField.put("cnFieldName", "乙");
        bField.put("type", "string");
        bField.put("required", bRequired);
        bField.put("defaultValue", "dv");
        return QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse",
                true,
                "fieldNames",
                List.of(
                        Map.of("fieldName", "a", "cnFieldName", "甲", "type", "string", "required", true),
                        bField,
                        Map.of("fieldName", "c", "cnFieldName", "丙", "type", "string", "required", true)),
                "maxResponse",
                3,
                "mockExtractedFields",
                mockFields,
                "railsConfig",
                Map.of(
                        "rails",
                        Map.of("execution", List.of(Map.of("action", "length_limit_validate"))),
                        "actions_config",
                        List.of(Map.of(
                                "action",
                                "length_limit_validate",
                                "action_extra_args",
                                Map.of("a", 10, "c", 10))))));
    }

    /**
     * PR#756 review (behavior) — a coerced 0 is not a real extraction result: the field stays
     * un-extracted, keeps being asked, and never enters extracted_key_fields
     * (questioner.py:1403-1406 {@code if v:}). Unit matrix: {@link questioner.QuestionerStateTruthyTest}.
     */
    @Test
    void pr756_zeroExtraction_doesNotEnterStateAndKeepsAsking() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse", true,
                "fieldNames",
                List.of(Map.of("fieldName", "age", "cnFieldName", "年龄", "type", "number", "required", true)),
                "maxResponse",
                3,
                "mockExtractedFields",
                Map.of("age", 0)));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        Map<String, Object> out = engine.invoke(Map.of("query", "年龄 0 岁"), null);
        // 0 is falsy in Python → field not extracted → hang and re-ask
        assertThat(out.get("hangState")).isEqualTo("INPUT_REQUIRED");
        Map<String, Object> stateMap = hangStateOf(out);
        assertThat(extractedOf(stateMap)).doesNotContainKey("age");
    }

    /**
     * PR#756 review (behavior) — {@code _update_param_default_value} gates on
     * {@code if default_value and ...}: a falsy default (0 / empty) never fills its slot
     * (questioner.py:1408-1416).
     */
    @Test
    void pr756_falsyDefaultValue_neverFillsItsSlot() {
        QuestionerConfig cfg = QuestionerConfig.fromNodeConfigs(Map.of(
                "extractFieldsFromResponse", true,
                "fieldNames",
                List.of(Map.of(
                        "fieldName", "age", "cnFieldName", "年龄", "type", "number",
                        "required", true, "defaultValue", 0)),
                "mockExtractedFields",
                Map.of("age", 18)));
        QuestionerEngine engine = new QuestionerEngine("q1", cfg);
        Map<String, Object> out = engine.invoke(Map.of("query", "年龄 18"), null);
        assertThat(out.get("questionerState")).isEqualTo("answered");
        assertThat(out).containsEntry("age", 18);
    }
}
