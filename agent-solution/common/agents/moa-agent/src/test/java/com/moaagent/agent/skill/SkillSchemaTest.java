/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 验证 Skill 数据契约拆分后的递归校验、类型约束和边界行为。
 *
 * @since 0.1.0
 */
class SkillSchemaTest {
    @Test
    void displayTitlesDoNotAffectRuntimeOrBusinessDescriptions() {
        var schema = SkillSchema.normalize(Map.of("type", "object", "title", "ROOT_DISPLAY_ONLY",
                "properties", Map.of("rows", Map.of("type", "array", "title", "ROWS_DISPLAY_ONLY",
                        "items", Map.of("type", "object", "title", "ITEM_DISPLAY_ONLY",
                                "properties", Map.of("duration", Map.of("type", "integer", "title",
                                        "DURATION_DISPLAY_ONLY", "description", "Reserve duration", "minimum", 1,
                                        "maximum", 1000)),
                                "required", List.of("duration"), "additionalProperties", false))),
                "required", List.of("rows"), "additionalProperties", false));
        String before = com.moaagent.agent.support.Json.write(schema);
        assertThat(SkillSchema.publicContract(schema)).isEqualTo(Map.of("type", "object",
                "properties", Map.of("rows", Map.of("type", "array", "items", Map.of("type", "object",
                        "properties", Map.of("duration", Map.of("type", "integer", "description", "Reserve duration",
                                "minimum", 1, "maximum", 1000)), "required", List.of("duration")))),
                "required", List.of("rows")));
        assertThat(com.moaagent.agent.support.Json.write(schema)).isEqualTo(before).contains("DURATION_DISPLAY_ONLY");
    }

    @Test
    void publicProjectionIsRecursiveAndDoesNotWeakenRuntimeValidation() {
        var schema = SkillSchema.normalize(Map.of("type", "object", "properties", Map.of(
                "labels", Map.of("type", "array", "maxItems", 1, "items", Map.of("type", "string",
                        "maxLength", 2, "enum", List.of("ok"))),
                "duration", Map.of("type", "number", "minimum", 1, "description", "Reserve duration")),
                "required", List.of("labels"), "additionalProperties", false));
        var before = com.moaagent.agent.support.Json.write(schema);
        var projection = SkillSchema.publicContract(schema);
        assertThat(projection.toString()).doesNotContain("maxLength", "maxItems", "additionalProperties")
                .contains("labels", "required", "enum", "minimum", "Reserve duration");
        assertThat(com.moaagent.agent.support.Json.write(schema)).isEqualTo(before);
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of("labels", List.of("ok", "ok"))))
                .hasMessageContaining("数组超限");
        assertThat(SkillSchema.publicContract(SkillSchema.normalize(Map.of("type", "object",
                "properties", Map.of(), "required", List.of(), "additionalProperties", false))))
                .isEqualTo(Map.of("type", "object"));
    }

    @Test
    void validatesNestedObjectsAndRejectsMissingOrAdditionalFields() {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("items"),
                "additionalProperties", false, "properties", Map.of("items", Map.of("type", "array",
                        "items", Map.of("type", "string"))));
        assertThatCode(() -> SkillSchema.validate(schema, Map.of("items", List.of("accepted"))))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of())).hasMessageContaining("对象字段");
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of("items", List.of(), "extra", true)))
                .hasMessageContaining("对象字段");
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of("items", List.of(42))))
                .hasMessageContaining("类型或枚举");
    }

    @Test
    void enforcesClosedObjectContract() {
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "object", "properties", Map.of(),
                "additionalProperties", false), Map.of())).hasMessageContaining("对象字段");
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "object", "properties", Map.of(),
                "required", List.of(), "additionalProperties", true), Map.of())).hasMessageContaining("对象字段");
    }

    @Test
    void validatesIntegralNumbersAndInclusiveNumericBounds() {
        Map<String, Object> schema = Map.of("type", "integer", "minimum", 1, "maximum", 2);
        assertThatCode(() -> SkillSchema.validate(schema, new BigDecimal("1.00"))).doesNotThrowAnyException();
        assertThatCode(() -> SkillSchema.validate(schema, 2)).doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(schema, 0)).hasMessageContaining("数值超出");
        assertThatThrownBy(() -> SkillSchema.validate(schema, 3)).hasMessageContaining("数值超出");
        assertThatThrownBy(() -> SkillSchema.validate(schema, new BigDecimal("1.5")))
                .hasMessageContaining("类型或枚举");
        assertThatCode(() -> SkillSchema.validate(Map.of("type", "number"), new BigDecimal("1.5")))
                .doesNotThrowAnyException();
    }

    @Test
    void enforcesTextAndArrayLimits() {
        Map<String, Object> text = Map.of("type", "string", "minLength", 1, "maxLength", 2);
        assertThatCode(() -> SkillSchema.validate(text, "ab")).doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(text, "")).hasMessageContaining("文本长度");
        assertThatThrownBy(() -> SkillSchema.validate(text, "abc")).hasMessageContaining("文本长度");
        Map<String, Object> array = Map.of("type", "array", "maxItems", 1, "items", text);
        assertThatCode(() -> SkillSchema.validate(array, List.of("ab"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(array, List.of("a", "b"))).hasMessageContaining("数组超限");
    }

    @Test
    void rejectsUnsupportedTypesConstraintsAndEnumValues() {
        assertThatCode(() -> SkillSchema.validate(Map.of("type", "boolean"), false)).doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "boolean"), "false"))
                .hasMessageContaining("类型或枚举");
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "unknown"), "value"))
                .hasMessageContaining("类型或枚举");
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "string", "pattern", ".*"), "value"))
                .hasMessageContaining("不支持");
        assertThatCode(() -> SkillSchema.validate(Map.of("type", "string", "enum", List.of("yes")), "yes"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> SkillSchema.validate(Map.of("type", "string", "enum", List.of("yes")), "no"))
                .hasMessageContaining("类型或枚举");
    }
}
