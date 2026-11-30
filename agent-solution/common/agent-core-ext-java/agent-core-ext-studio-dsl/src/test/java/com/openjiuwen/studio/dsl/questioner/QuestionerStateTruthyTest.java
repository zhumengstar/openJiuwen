/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * PR#756 review — Python truthiness of extracted Questioner field values.
 *
 * <p>Oracle {@code questioner.py} gates state updates on {@code if v:}
 * ({@code _update_state_of_key_fields} / {@code _update_param_default_value}); fields reach those
 * gates already coerced by TypeCoercer, so 0 / 0.0 / False / empty containers are falsy there.
 * Java keeps the literal-"null" string sentinel on top (Studio data may carry None as the string).
 *
 * @since 0.1.3
 */
class QuestionerStateTruthyTest {
    @Test
    void pythonFalsyValuesAreFalsy() {
        // null, empty string, literal "null" sentinel, zero numbers, False, empty containers
        assertThat(QuestionerState.truthyValue(null)).isFalse();
        assertThat(QuestionerState.truthyValue("")).isFalse();
        assertThat(QuestionerState.truthyValue("null")).isFalse();
        assertThat(QuestionerState.truthyValue(0)).isFalse();
        assertThat(QuestionerState.truthyValue(0L)).isFalse();
        assertThat(QuestionerState.truthyValue(0.0)).isFalse();
        assertThat(QuestionerState.truthyValue(Boolean.FALSE)).isFalse();
        assertThat(QuestionerState.truthyValue(List.of())).isFalse();
        assertThat(QuestionerState.truthyValue(Map.of())).isFalse();
    }

    @Test
    void pythonTruthyValuesAreTruthy() {
        // non-zero numbers, True, non-empty containers, plain strings (incl. "0" / "false")
        assertThat(QuestionerState.truthyValue(1)).isTrue();
        assertThat(QuestionerState.truthyValue(-1)).isTrue();
        assertThat(QuestionerState.truthyValue(0.5)).isTrue();
        assertThat(QuestionerState.truthyValue(Boolean.TRUE)).isTrue();
        assertThat(QuestionerState.truthyValue(List.of("a"))).isTrue();
        assertThat(QuestionerState.truthyValue(Map.of("k", 1))).isTrue();
        assertThat(QuestionerState.truthyValue("0")).isTrue();
        assertThat(QuestionerState.truthyValue("北京")).isTrue();
        // Python bool(float('nan')) is True
        assertThat(QuestionerState.truthyValue(Double.NaN)).isTrue();
    }
}
