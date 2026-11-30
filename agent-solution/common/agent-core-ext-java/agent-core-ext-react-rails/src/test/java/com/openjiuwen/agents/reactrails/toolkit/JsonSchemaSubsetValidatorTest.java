/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * 校验器数值语义测试——JSON 数值等价（1 / 1L / 1.0 同值）与整数宽松
 * typing（2.0 满足 integer、2.5 拒绝）。
 */
class JsonSchemaSubsetValidatorTest {
    @Test
    void doubleWithZeroFractionSatisfiesIntegerType() {
        assertThat(violations(2.0, Map.of("type", "integer"))).isEmpty();
    }

    @Test
    void fractionalDoubleRejectedByIntegerType() {
        assertThat(firstViolation(2.5, Map.of("type", "integer"))).contains("expected integer");
    }

    @Test
    void enumMatchesNumericsAcrossJavaBoxing() {
        assertThat(violations(1, Map.of("enum", List.of(1.0)))).isEmpty();
        assertThat(firstViolation(2, Map.of("enum", List.of(1.0)))).contains("not in enum");
    }

    @Test
    void uniqueItemsTreatsOneAndOneDotZeroAsDuplicate() {
        assertThat(firstViolation(List.of(1, 1.0, 2L), Map.of("type", "array", "uniqueItems", true)))
                .contains("not unique");
    }

    @Test
    void twoPow53AdjacentLiteralsFoldLikeOriginal() {
        // 原版 Ajv 全 double：2^53 相邻整数字面量折损同值——原版收的我们收（parity 优先）
        long above = 9_007_199_254_740_993L;
        long below = 9_007_199_254_740_992L;
        assertThat(violations(above, Map.of("enum", List.of(below))))
                .as("enum：折损同值＝成员匹配（与原版判定一致）").isEmpty();
        assertThat(violations(below, Map.of("type", "number", "minimum", above)))
                .as("数值界：折损同值＝满足下界（与原版判定一致）").isEmpty();
        assertThat(firstViolation(List.of(below, above), Map.of("type", "array", "uniqueItems", true)))
                .contains("not unique");
    }

    @Test
    void nestedNumericEqualityInContainers() {
        assertThat(violations(Map.of("v", 1.0), Map.of("enum", List.of(Map.of("v", 1))))).isEmpty();
    }

    @Test
    void bigIntegerSatisfiesIntegerType() {
        assertThat(violations(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
                Map.of("type", "integer"))).isEmpty();
    }

    @Test
    void lengthKeywordsCountCodePointsLikeOriginal() {
        String eightEmoji = "\uD83D\uDE00".repeat(8);
        assertThat(violations(eightEmoji, Map.of("type", "string", "maxLength", 15)))
                .as("8 emoji＝8 码点 ≤ maxLength 15（UTF-16 单元会误数成 16）").isEmpty();
        assertThat(firstViolation(eightEmoji, Map.of("type", "string", "maxLength", 7))).contains("maxLength");
        assertThat(violations("\uD83D\uDE00".repeat(5), Map.of("type", "string", "minLength", 5)))
                .as("5 emoji＝5 码点满足 minLength 5").isEmpty();
    }

    @Test
    void negativeZeroEqualsZeroLikeOriginal() {
        assertThat(violations(-0.0, Map.of("enum", List.of(0.0))))
                .as("-0.0 与 0 同值（原版 JS === 语义）").isEmpty();
        assertThat(firstViolation(List.of(0.0, -0.0), Map.of("type", "array", "uniqueItems", true)))
                .contains("not unique");
    }

    @Test
    void negativeZeroPassesBoundsLikeOriginal() {
        assertThat(violations(-0.0, Map.of("type", "number", "minimum", 0)))
                .as("-0.0 满足 minimum:0（JS 关系运算 -0 不小于 0）").isEmpty();
        assertThat(violations(0.0, Map.of("type", "number", "maximum", -0.0)))
                .as("0.0 满足 maximum:-0.0（序等同）").isEmpty();
        assertThat(firstViolation(-0.0, Map.of("type", "number", "exclusiveMaximum", 0)))
                .as("-0.0 与 0 等值→严格上界违例（JS -0 >= 0 为真；未归一的 Double.compare 会漏放）")
                .contains("exclusiveMaximum");
    }

    @Test
    void typeArrayMatchesAnyListedType() {
        // ["string","null"] 写法曾导致整个 schema 被拒
        Map<String, Object> nullable = Map.of("type", List.of("string", "null"));
        assertThat(violations("x", nullable)).isEmpty();
        assertThat(violations(null, nullable)).isEmpty();
        assertThat(firstViolation(1, nullable)).contains("expected one of [string, null]");
        assertThat(JsonSchemaSubsetValidator.isKnownTypeSpec(List.of("string", "null"))).isTrue();
        assertThat(JsonSchemaSubsetValidator.isKnownTypeSpec(List.of("string", "str"))).isFalse();
        assertThat(JsonSchemaSubsetValidator.isKnownTypeSpec(List.of())).isFalse();
        assertThat(JsonSchemaSubsetValidator.isKnownTypeSpec(List.of("null", "null"))).isFalse();
    }

    @Test
    void violationsCollectsEveryFailureNotJustTheFirst() {
        // 同时违反 enum 与 pattern 时须两条都报
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("id", "name"),
                "properties", Map.of("level", Map.of("type", "string", "enum", List.of("high", "low"),
                        "pattern", "^[a-z]+$")));
        assertThat(violations(Map.of("level", "MID"), schema))
                .containsExactly("at : missing required property: id", "at : missing required property: name",
                        "at /level: value not in enum [high, low] (got MID)",
                        "at /level: string does not match pattern \"^[a-z]+$\"");
        assertThat(violations(Map.of("id", 1, "name", "n"), schema)).isEmpty();
    }

    private static List<String> violations(final Object instance, final Map<String, Object> schema) {
        return JsonSchemaSubsetValidator.violations(instance, schema);
    }

    private static String firstViolation(final Object instance, final Map<String, Object> schema) {
        List<String> found = violations(instance, schema);
        assertThat(found).as("应有违例").isNotEmpty();
        return found.get(0);
    }
}
