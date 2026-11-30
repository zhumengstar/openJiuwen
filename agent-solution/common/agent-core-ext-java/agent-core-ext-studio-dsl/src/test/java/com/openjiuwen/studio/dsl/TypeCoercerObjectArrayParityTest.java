/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.util.TypeCoercer;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * H13 parity: object/array coerce matches Python {@code _coerce_value} — json.loads on strings,
 * failure/non-matching types return original value, never wrap into {@code {"value":…}} / {@code [v]}.
 *
 * @since 2026-09-28
 */
class TypeCoercerObjectArrayParityTest {
    @Test
    void object_jsonNullLiteral_becomesNull() {
        // H13: Python json.loads("null") → None; must not NPE-fallback to string "null".
        assertThat(TypeCoercer.coerce("null", "object", null, false)).isNull();
    }

    @Test
    void typedArray_jsonNumberString_returnsParsedNumber() {
        // H13: Python returns json.loads("123") == 123 when not a list.
        assertThat(TypeCoercer.coerce("123", "array<integer>", null, false)).isEqualTo(123);
    }

    @Test
    void object_parsesJsonStringToMap() {
        Object out = TypeCoercer.coerce("{\"a\":1}", "object", null, false);
        assertThat(out).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) out;
        assertThat(map.get("a")).isEqualTo(1);
    }

    @Test
    void object_keepsNonJsonStringAsOriginal() {
        assertThat(TypeCoercer.coerce("hello", "object", null, false)).isEqualTo("hello");
    }

    @Test
    void object_keepsNonMapNonStringAsOriginal() {
        assertThat(TypeCoercer.coerce(42, "object", null, false)).isEqualTo(42);
    }

    @Test
    void object_doesNotWrapIntoValueKey() {
        Object out = TypeCoercer.coerce("not-json", "object", null, false);
        assertThat(out).isEqualTo("not-json");
        assertThat(out).isNotInstanceOf(Map.class);
    }

    @Test
    void array_parsesJsonArrayString() {
        Object out = TypeCoercer.coerce("[\"a\",1]", "array", null, false);
        assertThat(out).isEqualTo(List.of("a", 1));
    }

    @Test
    void array_keepsNonJsonStringAsOriginal() {
        assertThat(TypeCoercer.coerce("hello", "array", null, false)).isEqualTo("hello");
    }

    @Test
    void array_doesNotWrapScalarIntoSingletonList() {
        assertThat(TypeCoercer.coerce(7, "array", null, false)).isEqualTo(7);
    }

    @Test
    void arrayOfInteger_parsesJsonThenCoercesItems() {
        Object out = TypeCoercer.coerce("[\"1\",\"2\"]", "array<integer>", null, false);
        assertThat(out).isEqualTo(List.of(1L, 2L));
    }

    @Test
    void arrayOfInteger_nonListStringReturnsOriginal() {
        assertThat(TypeCoercer.coerce("hello", "array<integer>", null, false)).isEqualTo("hello");
    }
}
