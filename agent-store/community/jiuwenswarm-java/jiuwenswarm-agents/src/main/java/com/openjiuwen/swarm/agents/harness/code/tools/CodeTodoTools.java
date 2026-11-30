/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.TodoTool;
import com.openjiuwen.swarm.agents.harness.code.prompt.CodeTodoToolPrompts;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Code-mode todo tools with CC-aligned descriptions and schemas.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/code/tools/code_todo_tools.py}.
 * The Python version subclasses {@code TodoCreateTool} / {@code TodoListTool} /
 * {@code TodoGetTool} / {@code TodoModifyTool} from openjiuwen. In Java the
 * parent class {@link TodoTool} is a single concrete class (not split into four
 * subclasses), so we provide builder methods that construct {@link ToolCard}
 * instances carrying the CC-aligned descriptions and schemas. The cards can be
 * registered on a {@link com.openjiuwen.harness.deep_agent.DeepAgent} via
 * {@code LocalFunction} wrappers — exactly how {@code TaskPlanningRail} does it.
 */
public final class CodeTodoTools {

    private CodeTodoTools() {
    }

    /**
     * Build a {@link ToolCard} for one of the code-mode todo tools.
     *
     * @param name           tool name (todo_create / todo_list / todo_get / todo_modify)
     * @param toolIdPrefix   prefix for the generated tool id
     * @param agentId        optional agent id; when present the suffix is the agent id,
     *                       otherwise a random UUID hex
     * @return configured tool card
     */
    public static ToolCard buildCodeTodoCard(String name, String toolIdPrefix, String agentId) {
        Object[] entry = CodeTodoToolPrompts.getCodeTodoToolPrompts().get(name);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown code todo tool name: " + name);
        }
        String description = (String) entry[0];
        @SuppressWarnings("unchecked")
        Map<String, Object> inputParams = entry[1] != null ? (Map<String, Object>) entry[1] : defaultEmptySchema();
        String toolId = agentId != null && !agentId.isBlank()
                ? toolIdPrefix + "_" + agentId
                : toolIdPrefix + "_" + UUID.randomUUID().toString().replace("-", "");
        ToolCard card = new ToolCard();
        card.setId(toolId);
        card.setName(name);
        card.setDescription(description);
        card.setInputParams(inputParams != null ? inputParams : defaultEmptySchema());
        return card;
    }

    /**
     * Build all four code-mode todo tool cards at once.
     *
     * @param agentId optional agent id for tool-id suffixing
     * @return list of tool cards for todo_create, todo_list, todo_get, todo_modify
     */
    public static List<ToolCard> buildAllCodeTodoCards(String agentId) {
        return List.of(
                buildCodeTodoCard("todo_create", "TodoCreateTool", agentId),
                buildCodeTodoCard("todo_list", "TodoListTool", agentId),
                buildCodeTodoCard("todo_get", "TodoGetTool", agentId),
                buildCodeTodoCard("todo_modify", "TodoModifyTool", agentId));
    }

    private static Map<String, Object> defaultEmptySchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", new HashMap<>());
        schema.put("required", List.of());
        return schema;
    }
}
