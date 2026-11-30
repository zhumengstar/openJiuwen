/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * M2 parity: Python {@code bool()} truthiness (#406 M2).
 *
 * <p>Oracle: {@code jiuwen.plugin.models.api_utils.transform_type} boolean branch — {@code bool(value)}.
 * Only {@code None}, numeric zero, the empty string and empty containers are false; everything else
 * (including {@code "false"}, {@code "0"} and non-zero numbers) is true.
 *
 * <p>{@link TypeCoercer#coerce} mirrors a different oracle — {@code flow_code.py::_coerce_value} —
 * whose boolean branch keeps a string-specific rule ({@code "true"}/{@code "1"}/{@code "yes"}) and
 * only falls back to {@code bool()} for non-string values; those cases are locked at the bottom.
 *
 * @since 2026-09-28
 */
class TypeCoercionParityTest {
    @Test
    void pythonTruthyStrings() {
        // bool("false") is True; bool("0") is True; bool("") is False
        assertThat(TypeCoercer.toBoolean("false")).isTrue();
        assertThat(TypeCoercer.toBoolean("0")).isTrue();
        assertThat(TypeCoercer.toBoolean("no")).isTrue();
        assertThat(TypeCoercer.toBoolean("")).isFalse();
        assertThat(TypeCoercer.toBoolean(null)).isFalse();
    }

    @Test
    void pythonTruthyNumbers() {
        assertThat(TypeCoercer.toBoolean(0)).isFalse();
        assertThat(TypeCoercer.toBoolean(0.0)).isFalse();
        assertThat(TypeCoercer.toBoolean(2)).isTrue(); // Java parseBoolean("2") is false
        assertThat(TypeCoercer.toBoolean(null)).isFalse();
        assertThat(TypeCoercer.toBoolean(0L)).isFalse();
        assertThat(TypeCoercer.toBoolean(-0.0d)).isFalse(); // bool(-0.0) is False
        assertThat(TypeCoercer.toBoolean(-3)).isTrue();
        assertThat(TypeCoercer.toBoolean(Double.NaN)).isTrue(); // bool(float("nan")) is True
    }

    @Test
    void pythonTruthyContainersAndOtherObjects() {
        assertThat(TypeCoercer.toBoolean(List.of())).isFalse();
        assertThat(TypeCoercer.toBoolean(List.of(0))).isTrue(); // bool([0]) is True
        assertThat(TypeCoercer.toBoolean(Map.of())).isFalse();
        assertThat(TypeCoercer.toBoolean(Map.of("k", 0))).isTrue();
        assertThat(TypeCoercer.toBoolean(Boolean.TRUE)).isTrue();
        assertThat(TypeCoercer.toBoolean(Boolean.FALSE)).isFalse();
        assertThat(TypeCoercer.toBoolean(new Object())).isTrue();
    }

    @Test
    void flowCodeCoercionKeepsOracleStringRuleAndBoolFallback() {
        // flow_code.py::_coerce_value boolean branch: bool passthrough → string rule → bool(value).
        assertThat(TypeCoercer.coerce("true", "boolean", null)).isEqualTo(true);
        assertThat(TypeCoercer.coerce("yes", "boolean", null)).isEqualTo(true);
        assertThat(TypeCoercer.coerce("false", "boolean", null)).isEqualTo(false);
        assertThat(TypeCoercer.coerce("0", "boolean", null)).isEqualTo(false);
        assertThat(TypeCoercer.coerce("no", "boolean", null)).isEqualTo(false);
        assertThat(TypeCoercer.coerce(Boolean.FALSE, "boolean", null)).isEqualTo(false);
        // Non-string values fall through to bool(value): only zero / empty is false.
        assertThat(TypeCoercer.coerce(2, "boolean", null)).isEqualTo(true);
        assertThat(TypeCoercer.coerce(0, "boolean", null)).isEqualTo(false);
        assertThat(TypeCoercer.coerce(List.of(), "boolean", null)).isEqualTo(false);
        assertThat(TypeCoercer.coerce(List.of("x"), "boolean", null)).isEqualTo(true);
        // None stays None on this path (oracle returns value unchanged), it is not coerced to False.
        assertThat(TypeCoercer.coerce(null, "boolean", null)).isNull();
        // array<boolean> items go through the same string rule (test_flow_code_type_coercion.py).
        assertThat(TypeCoercer.coerce(List.of("true", "false", "1", "0"), "array<boolean>", null))
                .isEqualTo(List.of(true, false, true, false));
    }
}
