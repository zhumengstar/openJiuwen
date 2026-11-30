/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * structured_output 契约测试——校验通过/必填缺失/类型不符/非法 schema 四态
 * （校验走 DaJsonSchemaValidator，关键字覆盖以工具描述声明为准）。
 */
class DaStructuredOutputToolTest {
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    @Test
    void dataGivenAsJsonText_isDecodedThenValidated() {
        // 10-20 实测 qwen3.5-plus 把 data 一律写成 JSON 字符串
        DaStructuredOutputTool tool = new DaStructuredOutputTool();
        Map<String, Object> schema = Map.of("type", "array", "items", Map.of("type", "object",
                "properties", Map.of("price", Map.of("type", "number", "maximum", 0.5)), "required", List.of("price")));
        assertThat(asToolOutput(tool.invoke(Map.of("schema", schema, "data", "[{\"price\": 0.298}]"), Map.of()))
                .isSuccess()).isTrue();
        ToolOutput tooHigh = asToolOutput(tool.invoke(Map.of("schema", schema, "data", "[{\"price\": 0.9}]"),
                Map.of()));
        assertThat(tooHigh.isSuccess()).isFalse();
        assertThat(tooHigh.getError()).contains("Schema validation failed").doesNotContain("but was string");
        assertThat(asToolOutput(tool.invoke(Map.of("schema", Map.of("type", "string"), "data", "[x]"), Map.of()))
                .isSuccess()).as("schema 要字符串时不解析").isTrue();
    }

    @Test
    void typeArraysAcceptedAndAllViolationsReported() {
        // 10-20 复测 CK-24b（["string","null"] 整个 schema 被拒）、SO-03（只报第一处违例）
        DaStructuredOutputTool tool = new DaStructuredOutputTool();
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                "alias", Map.of("type", List.of("string", "null")),
                "level", Map.of("type", "string", "enum", List.of("high", "low"), "pattern", "^[a-z]+$")));
        Map<String, Object> nullAlias = new HashMap<>();
        nullAlias.put("alias", null);
        nullAlias.put("level", "high");
        assertThat(asToolOutput(tool.invoke(Map.of("schema", schema, "data", nullAlias), Map.of())).isSuccess())
                .isTrue();
        ToolOutput both = asToolOutput(tool.invoke(Map.of("schema", schema, "data", Map.of("level", "MID")), Map.of()));
        assertThat(both.getError()).contains("value not in enum").contains("does not match pattern");
        assertThat(asToolOutput(tool.invoke(Map.of("schema", Map.of("type", List.of("string", "str")), "data", "x"),
                Map.of())).getError()).contains("Schema compilation error");
    }

    @Test
    void validDataPassesThroughWithStructuredFlag() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of("name", Map.of("type", "string")),
                        "required", List.of("name")),
                "data", Map.of("name", "报告A")), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        if (result.getData() instanceof Map<?, ?> data) {
            assertThat(data.get("structured")).isEqualTo(true);
            if (data.get("data") instanceof Map<?, ?> inner) {
                assertThat(inner.get("name")).isEqualTo("报告A");
            } else {
                fail("expected map data.data but was: " + data.get("data").getClass());
            }
        } else {
            fail("expected map data but was: " + result.getData().getClass());
        }
    }

    @Test
    void missingRequiredPropertyFailsWithMessage() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of("name", Map.of("type", "string")),
                        "required", List.of("name")),
                "data", Map.of("other", "x")), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("Schema validation failed").contains("name");
    }

    @Test
    void typeMismatchAndRecursiveArrayValidation() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput mismatch = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of("count", Map.of("type", "integer"))),
                "data", Map.of("count", "many")), Map.of()));
        assertThat(mismatch.getError()).contains("integer");

        ToolOutput arrayOk = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array",
                        "items", Map.of("type", "string")),
                "data", List.of("a", "b")), Map.of()));
        assertThat(arrayOk.isSuccess()).as("数组 items 递归校验通过").isTrue();

        ToolOutput arrayBad = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array",
                        "items", Map.of("type", "string")),
                "data", List.of("a", 42)), Map.of()));
        assertThat(arrayBad.getError()).contains("expected string");
    }

    @Test
    void malformedInputsAreParamErrors() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput noSchema = asToolOutput(tool.invoke(Map.of("data", Map.of()), Map.of()));
        ToolOutput noData = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object")), Map.of()));
        ToolOutput typeless = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("properties", Map.of()),
                "data", Map.of()), Map.of()));

        assertThat(noSchema.getError()).contains("schema must be a valid JSON Schema object");
        assertThat(noData.getError()).contains("data is required");
        assertThat(typeless.getError()).as("无 type 键的 schema 拒绝（工具形态预检口径）")
                .contains("Schema compilation error");
    }

    @Test
    void malformedKeywordValuesAreSchemaErrors() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput enumAsString = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "enum", "red,green"),
                "data", "red"), Map.of()));
        ToolOutput minimumQuoted = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "integer", "minimum", "18"),
                "data", 5), Map.of()));
        ToolOutput emptyEnum = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "enum", List.of()),
                "data", "red"), Map.of()));
        ToolOutput nestedBadPattern = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array",
                        "items", Map.of("type", "string", "pattern", 7)),
                "data", List.of("a")), Map.of()));

        assertThat(enumAsString.isSuccess()).as("enum 字符串形态拒绝（不静默放行）").isFalse();
        assertThat(minimumQuoted.isSuccess()).as("带引号数值界拒绝").isFalse();
        assertThat(emptyEnum.isSuccess()).as("空 enum 拒绝").isFalse();
        assertThat(nestedBadPattern.isSuccess()).as("嵌套畸形 pattern 拒绝（递归预检）").isFalse();
        assertThat(enumAsString.getError()).contains("Schema compilation error");

        ToolOutput propertyAsString = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of("name", "string")),
                "data", Map.of("name", 1)), Map.of()));
        assertThat(propertyAsString.isSuccess()).as("属性值非对象形态拒绝（不静默放行）").isFalse();

        ToolOutput typelessItems = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array", "items", Map.of()),
                "data", List.of("a", 1)), Map.of()));
        assertThat(typelessItems.isSuccess()).as("无 type 子 schema 合法（仅顶层要求 type）").isTrue();

        ToolOutput typoType = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "interger"),
                "data", 5), Map.of()));
        assertThat(typoType.isSuccess()).as("未知类型名拒绝（不静默恒真）").isFalse();

        ToolOutput nestedTypoType = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array", "items", Map.of("type", "int")),
                "data", List.of(1)), Map.of()));
        assertThat(nestedTypoType.isSuccess()).as("嵌套未知类型名拒绝").isFalse();

        ToolOutput badPatternNonStringData = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "number", "pattern", "["),
                "data", 5), Map.of()));
        assertThat(badPatternNonStringData.isSuccess()).as("非法正则不依赖数据形态即拒").isFalse();
    }

    @Test
    void keywordValueConstraintsMatchOriginalCompileRejection() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        // 原版 Ajv 编译期拒的值级形态（meta-schema 域），预检同拒
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "minLength", -1),
                "data", "abc"), Map.of())).isSuccess()).as("负长度界拒").isFalse();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "minLength", 2.5),
                "data", "abc"), Map.of())).isSuccess()).as("分数长度界拒").isFalse();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object", "required", List.of(1)),
                "data", Map.of()), Map.of())).isSuccess()).as("required 非字符串元素拒").isFalse();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object", "required", List.of("a", "a")),
                "data", Map.of("a", 1)), Map.of())).isSuccess()).as("required 重复元素拒").isFalse();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "enum", List.of("a", "a")),
                "data", "a"), Map.of())).isSuccess()).as("enum 重复元素拒").isFalse();

        // 整值 double 按原版 Number.isInteger 收（5.0＝5）
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "minLength", 5.0),
                "data", "abcde"), Map.of())).isSuccess()).as("整值 double 5.0＝5").isTrue();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "minLength", 5.0),
                "data", "abcd"), Map.of())).isSuccess()).as("整值 double 界生效").isFalse();

        // 上界守卫（三面判别，整数域——旧 intValue()/longValue() 截断把 4294967301
        // 折成 5，三条在旧代码下全误拒；DA 长上下文的真实大界场景）
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array", "maxItems", 4294967301L),
                "data", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)), Map.of())).isSuccess())
                .as("maxItems 超 int 上限不回绕（数组面）").isTrue();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "maxLength", 4294967301L),
                "data", "0123456789"), Map.of())).isSuccess())
                .as("maxLength 超 int 上限不回绕（字符串面）").isTrue();
    }

    @Test
    void bigIntegerBoundsAndNullKeywordValuesFollowOriginalSemantics() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        // BigInteger 界不经 longValue 低位截断（整数域 compareTo——旧截断会把
        // 2^63 下界折成 Long.MIN_VALUE 漏放、2^64+5 上界折成 5 误拒）
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "minLength", BigInteger.TWO.pow(63)),
                "data", "abc"), Map.of())).isSuccess())
                .as("2^63 级下界：真实长度必低于——违例（旧截断漏放）").isFalse();
        assertThat(asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "array",
                        "maxItems", BigInteger.TWO.pow(64).add(BigInteger.valueOf(5))),
                "data", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)), Map.of())).isSuccess())
                .as("2^64+5 上界不回绕成 5（数组面，10 项仍放行）").isTrue();

        // 显式 null 值＝形态不良（原版 Ajv 编译期拒；缺席才是合法不声明）
        Map<String, Object> nullMinLength = new HashMap<>();
        nullMinLength.put("type", "string");
        nullMinLength.put("minLength", null);
        assertThat(asToolOutput(tool.invoke(Map.of("schema", nullMinLength, "data", "abc"), Map.of()))
                .isSuccess()).as("minLength 显式 null 拒").isFalse();

        Map<String, Object> nullRequired = new HashMap<>();
        nullRequired.put("type", "object");
        nullRequired.put("required", null);
        assertThat(asToolOutput(tool.invoke(Map.of("schema", nullRequired, "data", Map.of()), Map.of()))
                .isSuccess()).as("required 显式 null 拒").isFalse();

        Map<String, Object> nestedNullType = new HashMap<>();
        nestedNullType.put("type", "object");
        Map<String, Object> propSchema = new HashMap<>();
        propSchema.put("type", null);
        nestedNullType.put("properties", Map.of("x", propSchema));
        assertThat(asToolOutput(tool.invoke(
                Map.of("schema", nestedNullType, "data", Map.of("x", 1)), Map.of())).isSuccess())
                .as("嵌套 type 显式 null 拒").isFalse();
    }
}
