/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compatibility shims for OpenJiuWen todo tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.todo_compat}.
 *
 * <p>Some clients send task deletion as an update payload with
 * {@code {"status": "deleted"}} rather than the canonical
 * {@code {"action": "delete", "ids": [...]}}. The upstream tool rejects that
 * status, leaving the task pending. This shim preserves the canonical behavior
 * while treating those update statuses as delete/cancel operations.
 *
 * <p><b>Java adaptation:</b> Python subclasses {@code TodoModifyTool} and
 * monkeypatches the module export. Since agent-core-java does not yet expose
 * a {@code TodoModifyTool} class to subclass, the update logic is provided
 * as a static helper that the rail can call directly.
 */
public final class TodoCompat {

    private static final Logger LOG = LoggerFactory.getLogger(TodoCompat.class);

    private TodoCompat() {
    }

    /**
     * Process a batch todo update, treating {@code "deleted"}/{@code "delete"}
     * status values as deletion operations.
     *
     * @param sessionId     the session id
     * @param todosData     the update payload (list of todo dicts)
     * @param currentTodos  the current todo list
     * @param saver         callback to persist the updated todos
     * @return a human-readable summary of the changes
     */
    @SuppressWarnings("unchecked")
    public static String updateTodos(
            String sessionId,
            List<Object> todosData,
            List<TodoItem> currentTodos,
            java.util.function.BiConsumer<String, List<TodoItem>> saver) {

        if (todosData == null) {
            throw new IllegalArgumentException("Batch update failed: 'todos' must be a list");
        }

        Map<String, TodoItem> todoMap = new LinkedHashMap<>();
        for (TodoItem todo : currentTodos) {
            todoMap.put(todo.getId(), todo);
        }

        Set<String> deletedIds = new HashSet<>();
        int updatedCount = 0;

        for (Object itemObj : todosData) {
            if (!(itemObj instanceof Map)) {
                continue;
            }
            Map<String, Object> todoData = (Map<String, Object>) itemObj;
            String todoId = stringOr(todoData.get("id"));
            if (todoId.isEmpty()) {
                throw new IllegalArgumentException("Batch update failed: Missing required field: 'id'");
            }
            if (!todoMap.containsKey(todoId)) {
                throw new IllegalArgumentException(
                        "Batch update failed: Task with ID '" + todoId + "' not found");
            }

            Object statusValue = todoData.get("status");
            String statusStr = statusValue == null ? "" : statusValue.toString();
            if (statusStr.equals("deleted") || statusStr.equals("delete")) {
                deletedIds.add(todoId);
                continue;
            }

            TodoItem current = todoMap.get(todoId);
            if (todoData.containsKey("content")) {
                current.setContent(stringOr(todoData.get("content")));
            }
            if (todoData.containsKey("activeForm")) {
                current.setActiveForm(stringOr(todoData.get("activeForm")));
            }
            if (todoData.containsKey("description")) {
                current.setDescription(stringOr(todoData.get("description")));
            }
            if (todoData.containsKey("status")) {
                if (statusStr.equals("canceled")) {
                    statusStr = "cancelled";
                }
                try {
                    current.setStatus(TodoStatus.valueOf(statusStr.toUpperCase()));
                } catch (IllegalArgumentException e) {
                    LOG.warn("[TodoCompat] unknown status value: {}", statusStr);
                }
            }
            if (todoData.containsKey("selected_model_id")) {
                current.setSelectedModelId(stringOr(todoData.get("selected_model_id")));
            }
            updatedCount++;
        }

        List<TodoItem> updatedTodos = new ArrayList<>();
        for (TodoItem todo : currentTodos) {
            if (!deletedIds.contains(todo.getId())) {
                updatedTodos.add(todo);
            }
        }
        validateSingleInProgress(updatedTodos);
        if (saver != null) {
            saver.accept(sessionId, updatedTodos);
        }

        List<String> parts = new ArrayList<>();
        if (updatedCount > 0) {
            parts.add("Successfully updated " + updatedCount + " task(s)");
        }
        if (!deletedIds.isEmpty()) {
            List<String> sortedIds = new ArrayList<>(deletedIds);
            java.util.Collections.sort(sortedIds);
            parts.add("Successfully deleted " + deletedIds.size()
                    + " task(s) (IDs: " + String.join(", ", sortedIds) + ")");
        }
        return parts.isEmpty() ? "No task changes applied" : String.join("; ", parts);
    }

    /**
     * Validate that at most one todo is in progress.
     *
     * @param todos the todo list to validate
     */
    private static void validateSingleInProgress(List<TodoItem> todos) {
        int inProgress = 0;
        for (TodoItem todo : todos) {
            if (todo.getStatus() == TodoStatus.IN_PROGRESS) {
                inProgress++;
            }
        }
        if (inProgress > 1) {
            throw new IllegalArgumentException(
                    "Batch update failed: Only one task can be in_progress at a time");
        }
    }

    private static String stringOr(Object value) {
        return value == null ? "" : value.toString();
    }
}
