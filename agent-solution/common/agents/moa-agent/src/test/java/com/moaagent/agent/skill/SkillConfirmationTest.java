/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 SkillConfirmation 的行为与回归场景。
 *
 * @since 0.1.0
 */
class SkillConfirmationTest {
    @Test
    void displaysLabelsAndExactValuesWithoutInventingUnits() {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("option_id", Map.of("type", "string", "title", "方案编号"));
        properties.put("option_name", Map.of("type", "string", "description", "方案名称"));
        properties.put("duration", Map.of("type", "string", "title", "预订时长（分钟）", "description", "不得改写时长"));
        var schema = Map.<String, Object>of("type", "object", "properties", properties,
                "required", List.of("option_id", "option_name", "duration"), "additionalProperties", false);
        var empty = Map.<String, Object>of("type", "object", "properties", Map.of(),
                "required", List.of(), "additionalProperties", false);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "预订场地方案", null, null, null,
                null, "reserve.py", schema, empty, Map.of(), true, true, 1);
        var arguments = Map.<String, Object>of("option_id", "ROOM0002", "option_name", "会议室A-0002",
                "duration", "100.00");
        assertThat(SkillConfirmation.render(operation, arguments)).contains("确认执行：预订场地方案",
                "- 方案编号：ROOM0002", "- 方案名称：会议室A-0002", "- 预订时长（分钟）：100.00")
                .doesNotContain("参数：{", "不得改写时长");
        assertThat(arguments).containsEntry("duration", "100.00");
        assertThat(SkillSchema.publicContract(SkillSchema.normalize(schema)).toString())
                .contains("option_id", "方案名称", "不得改写时长")
                .doesNotContain("title", "方案编号", "预订时长（分钟）");
    }

    @Test
    void unlabeledAndMultilineFieldsRenderSafely() {
        var schema = Map.<String, Object>of("type", "object", "properties",
                Map.of("note", Map.of("type", "string")), "required", List.of("note"),
                "additionalProperties", false);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "操作", null, null, null,
                null, "execute.py", schema, schema, Map.of(), true, false, 1);
        String rendered = SkillConfirmation.render(operation, Map.of("note", "原文\n- 时长：0"));
        assertThat(rendered).contains("- note：原文\\n- 时长：0").doesNotContain("\n- 时长：0");
    }
}
