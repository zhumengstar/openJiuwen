/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.foundation.tool.Tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * SkillToolsTest
 *
 * @since 2026-10-06
 */
class SkillToolsTest {
    private static final Map<String, Object> EMPTY_OBJECT = Map.of(
            "type", "object", "properties", Map.of(), "required", List.of(), "additionalProperties", false);

    @Test
    void markdownSkillDoesNotExposeResultOrExplicitCompletionTools() {
        assertThat(names(SkillTools.create(Map.of())))
                .containsExactly("cancel_skill", "read_file");
    }

    @Test
    void terminalSkillKeepsResultLookupWithoutExplicitCompletionTool() {
        Map<String, SkillOperation> operations = Map.of("reserve", operation(true, false));

        assertThat(names(SkillTools.create(operations)))
                .containsExactly("call_mcp", "cancel_skill", "read_file", "skill_results");
    }

    @Test
    void nonTerminalSkillKeepsToolsWithoutCompletion() {
        Map<String, SkillOperation> operations = Map.of("lookup", operation(false, false));

        assertThat(names(SkillTools.create(operations)))
                .containsExactly("call_mcp", "cancel_skill", "read_file", "skill_results");
    }

    private static List<String> names(List<Object> tools) {
        return tools.stream().map(Tool.class::cast)
                .map(tool -> assertInstanceOf(ToolInfo.class, tool.getCard().toolInfo()).getName()).sorted().toList();
    }

    private static SkillOperation operation(boolean terminal, boolean confirmationRequired) {
        return new SkillOperation(SkillOperation.Type.SCRIPT, "测试操作", null, null, null,
                null, "result.py", EMPTY_OBJECT, EMPTY_OBJECT, Map.of(), confirmationRequired, terminal, 1);
    }
}
