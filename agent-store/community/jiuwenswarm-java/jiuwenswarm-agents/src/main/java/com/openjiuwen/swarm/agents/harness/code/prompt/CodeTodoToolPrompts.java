/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.prompt;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * CC-aligned todo tool descriptions and schemas for code mode.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.code.prompt.code_todo_tool_prompts}.
 */
public final class CodeTodoToolPrompts {

    private CodeTodoToolPrompts() {
    }

    public static final String CODE_TODO_CREATE_DESCRIPTION_EN = """
            Create a todo list for the current session. Scale the list to how complex the work actually is.

            ## When to skip (do the work directly)

            - Single focused change: one bug, one function, one config tweak, or a short answer
            - A few related edits with no real phase boundaries (rename, small refactor)
            - You can finish in one continuous pass without losing track

            ## How many items

            | Complexity | Items | Examples |
            |------------|-------|----------|
            | Medium | 2\u20133 | Greenfield app: backend, frontend/UI, verify end-to-end |
            | Complex | 4\u20136 max | Multi-service feature, large refactor, many deliverables, unclear order |
            | User asks for a plan | Match their structure | Still prefer outcomes over files |

            Do NOT mirror the user's spec headings (Section 1, Section 2\u2026) or project file list as separate todos.
            Do NOT create one todo per file unless the user explicitly asks for file-level tracking.

            ## Granularity

            - Each item = one outcome or phase (e.g. "Implement Flask API and SQLite", "Build Canvas game UI", "Verify server and score flow").
            - Each task needs id, content, activeForm, and description; keep them brief.
            - Include verification in the last milestone \u2014 do not add separate todos per curl, test, or check.

            ## Usage

            Call once before substantive work. Prefer todo_create in parallel with the first write/bash when possible \u2014 avoid a todo-only first round.

            {"tasks": [{"id": "backend", "content": "Implement Flask backend", "activeForm": "Implementing Flask backend", "description": "app.py, SQLite scores API, static routes"}, {"id": "verify", "content": "Verify end-to-end", "activeForm": "Verifying end-to-end", "description": "Run app, exercise APIs, confirm game loads"}]}
            """;

    public static final String CODE_TODO_LIST_DESCRIPTION_EN = """
            List all todos for the current session.

            Use rarely \u2014 only when the plan is unclear, after a long interruption, or the user asks.
            Do not call routinely between steps; use todo_modify to update progress instead.
            """;

    public static final String CODE_TODO_GET_DESCRIPTION_EN = """
            Get full details for one todo by id. Use only when you need fields not visible in recent todo_modify results.
            """;

    public static final String CODE_TODO_MODIFY_DESCRIPTION_EN = """
            Update todo items for the current session.

            ## Prefer efficiency

            - Mark a milestone completed and start the next in the same response as the next write/bash/edit \u2014 parallel tool calls when independent.
            - Avoid todo-only rounds: do not call todo_modify alone just to flip status unless wrapping up.
            - Batch multiple updates in one call (e.g. complete backend + set frontend in_progress).

            ## Actions

            - update: change status or fields \u2014 mark completed as soon as a milestone is done
            - append: add follow-up milestones when scope genuinely expands (use sparingly; prefer 4\u20136 total items)
            - cancel / delete: remove items that are no longer needed
            - insert_after / insert_before: only for mid-plan scope changes, not file-by-file progress

            To replace the entire plan, call todo_create instead of many inserts.

            Do not create a new todo for each file written or each verification command.
            """;

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getCodeTodoCreateInputParams() {
        Map<String, Object> idProp = prop("string", "Short semantic task id (e.g. 'backend', 'frontend', 'verify'). Unique within the session.");
        Map<String, Object> contentProp = prop("string", "Brief outcome-based title (phase or deliverable, not a filename).");
        Map<String, Object> activeFormProp = prop("string", "Present-tense spinner label; keep short.");
        Map<String, Object> descriptionProp = prop("string", "What this phase achieves; one or two sentences. May mention multiple files.");

        Map<String, Object> taskItem = new LinkedHashMap<>();
        Map<String, Object> taskItemProps = new LinkedHashMap<>();
        taskItemProps.put("id", idProp);
        taskItemProps.put("content", contentProp);
        taskItemProps.put("activeForm", activeFormProp);
        taskItemProps.put("description", descriptionProp);
        taskItem.put("type", "object");
        taskItem.put("properties", taskItemProps);
        taskItem.put("required", java.util.Arrays.asList("id", "content", "activeForm", "description"));

        Map<String, Object> tasksProp = new LinkedHashMap<>();
        tasksProp.put("type", "array");
        tasksProp.put("description", "Outcome-based milestones scaled to complexity: skip todos for trivial work; 2\u20133 for medium multi-phase work; 4\u20136 max for complex work. Each task requires id, content, activeForm, and description.");
        tasksProp.put("items", taskItem);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("tasks", tasksProp);
        result.put("properties", props);
        result.put("required", java.util.Arrays.asList("tasks"));
        return result;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getCodeTodoModifyInputParams() {
        Map<String, Object> itemProps = new LinkedHashMap<>();
        itemProps.put("id", prop("string", "Short semantic task id (e.g. 'backend', 'frontend', 'verify'). Unique within the session."));
        itemProps.put("content", prop("string", "Brief outcome-based title (phase or deliverable, not a filename)."));
        itemProps.put("activeForm", prop("string", "Present-tense spinner label; keep short."));
        itemProps.put("description", prop("string", "What this phase achieves; one or two sentences. May mention multiple files."));
        itemProps.put("status", Map.of(
                "type", "string",
                "description", "Task status.",
                "enum", java.util.Arrays.asList("pending", "in_progress", "completed", "cancelled")
        ));

        Map<String, Object> todoItem = new LinkedHashMap<>();
        todoItem.put("type", "object");
        todoItem.put("properties", itemProps);

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("action", prop("string", "One of: update, delete, cancel, append, insert_after, insert_before."));
        props.put("ids", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Task ids for delete or cancel."));
        props.put("todos", Map.of("type", "array", "description", "Tasks to update or append. Prefer batching several status changes in one call.", "items", todoItem));
        props.put("todo_data", Map.of("type", "object", "description", "Target and items for insert_after / insert_before."));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "object");
        result.put("properties", props);
        result.put("required", java.util.Arrays.asList("action"));
        return result;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getCodeTodoGetInputParams() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", prop("string", "Short semantic task id (e.g. 'backend', 'frontend', 'verify'). Unique within the session."));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "object");
        result.put("properties", props);
        result.put("required", java.util.Arrays.asList("id"));
        return result;
    }

    /**
     * Returns a map of tool name -> (description, inputParams).
     */
    public static Map<String, Object[]> getCodeTodoToolPrompts() {
        Map<String, Object[]> prompts = new LinkedHashMap<>();
        prompts.put("todo_create", new Object[]{CODE_TODO_CREATE_DESCRIPTION_EN, getCodeTodoCreateInputParams()});
        prompts.put("todo_list", new Object[]{CODE_TODO_LIST_DESCRIPTION_EN, Map.of("type", "object", "properties", new LinkedHashMap<>(), "required", java.util.Arrays.asList())});
        prompts.put("todo_get", new Object[]{CODE_TODO_GET_DESCRIPTION_EN, getCodeTodoGetInputParams()});
        prompts.put("todo_modify", new Object[]{CODE_TODO_MODIFY_DESCRIPTION_EN, getCodeTodoModifyInputParams()});
        return prompts;
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        return p;
    }
}
