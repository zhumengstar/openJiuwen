/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * {@link PythonLiteralEval} keyword normalization must stay quote-aware: Python spellings inside
 * string literals are values, not literals (mirrors {@code ast.literal_eval} semantics).
 *
 * @since 0.1.1
 */
class PythonLiteralEvalTest {
    @Test
    void rewritesBarePythonKeywordsOutsideQuotes() {
        assertThat(evaluateMap("{'ready': True, 'done': False, 'x': None}"))
                .containsEntry("ready", true)
                .containsEntry("done", false)
                .containsEntry("x", null);
    }

    @Test
    void keepsQuotedPythonKeywordSpellings() {
        assertThat(evaluateMap("{\"ok\": \"True\", \"no\": \"False\", \"note\": \"None of them\"}"))
                .containsEntry("ok", "True")
                .containsEntry("no", "False")
                .containsEntry("note", "None of them");
    }

    @Test
    void keepsSingleQuotedPythonKeywordSpellings() {
        assertThat(evaluateMap("{'ok': 'True', 'note': 'None'}"))
                .containsEntry("ok", "True")
                .containsEntry("note", "None");
    }

    @Test
    void keepsEscapedQuotesInsideStrings() {
        assertThat(evaluateMap("{\"q\": \"say \\\"True\\\" aloud\"}"))
                .containsEntry("q", "say \"True\" aloud");
    }

    @Test
    void stillRejectsBareJsonKeywords() {
        assertThatThrownBy(() -> PythonLiteralEval.evaluate("{\"a\": true}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON keyword");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evaluateMap(String literal) {
        return (Map<String, Object>) PythonLiteralEval.evaluate(literal).orElseThrow();
    }
}
