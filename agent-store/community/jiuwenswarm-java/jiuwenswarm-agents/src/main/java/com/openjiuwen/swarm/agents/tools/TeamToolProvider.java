/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.agentteams.tools.TeamBackend;
import com.openjiuwen.agentteams.tools.TeamTools;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MessageDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamToolException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Role-filtered team tools exposed only by a bound Team runtime. */
public final class TeamToolProvider implements SwarmToolProvider {
    @Override
    public String id() {
        return "swarm.team";
    }

    @Override
    public int order() {
        return 80;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        TeamToolRuntime runtime = context.runtimeBindings().teamToolRuntime();
        if (runtime != null) {
            return dynamicTools(runtime);
        }
        TeamBackend backend = context.runtimeBindings().teamBackend();
        if (backend == null) {
            return List.of();
        }
        return List.copyOf(TeamTools.createTeamTools(context.runtimeBindings().teamRole(), backend));
    }

    private static List<Tool> dynamicTools(TeamToolRuntime runtime) {
        return List.of(
                ToolSupport.contextFunction("team.build_team", "build_team",
                        "Confirm and describe the Team already bound to this session.", buildTeamSchema(),
                        (inputs, kwargs) -> invoke(() -> runtime.buildTeam(ToolSupport.sessionId(kwargs),
                                teamDraft(inputs)))),
                ToolSupport.contextFunction("team.spawn_teammate", "spawn_teammate",
                        "Create a new AI teammate in the current dynamic or hybrid Team.",
                        spawnTeammateSchema(), (inputs, kwargs) -> invoke(() -> runtime.spawnTeammate(
                                ToolSupport.sessionId(kwargs), memberDraft(inputs)))),
                ToolSupport.contextFunction("team.create_task", "create_task",
                        "Create Team tasks in the current active Team run. Each task requires a title and content.",
                        createTaskSchema(), (inputs, kwargs) -> invoke(() -> runtime.createTasks(
                                ToolSupport.sessionId(kwargs), taskDrafts(inputs.get("tasks"))))),
                ToolSupport.contextFunction("team.update_task", "update_task",
                        "Update or cancel a task in the current active Team run.", updateTaskSchema(),
                        (inputs, kwargs) -> invoke(() -> runtime.updateTask(ToolSupport.sessionId(kwargs),
                                taskUpdate(inputs)))),
                ToolSupport.contextFunction("team.list_members", "list_members",
                        "List members and runtime states for the current active Team run.",
                        ToolSupport.schema(Map.of(), List.of()),
                        (inputs, kwargs) -> invoke(() -> runtime.listMembers(ToolSupport.sessionId(kwargs)))),
                ToolSupport.contextFunction("team.view_task", "view_task",
                        "View one or more tasks in the current active Team run.", viewTaskSchema(),
                        (inputs, kwargs) -> invoke(() -> runtime.viewTasks(ToolSupport.sessionId(kwargs),
                                new TaskQuery(text(inputs.get("action"), "list"), text(inputs.get("task_id"), ""),
                                        text(inputs.get("status"), ""))))),
                ToolSupport.contextFunction("team.send_message", "send_message",
                        "Send a durable message to one or more Team members, or broadcast to the Team.",
                        sendMessageSchema(), (inputs, kwargs) -> invoke(() -> runtime.sendMessage(
                                ToolSupport.sessionId(kwargs), messageDraft(inputs)))));
    }

    private static Map<String, Object> buildTeamSchema() {
        return ToolSupport.schema(Map.of(
                "display_name", ToolSupport.stringProperty("Team display name"),
                "team_desc", ToolSupport.stringProperty("Team description"),
                "leader_display_name", ToolSupport.stringProperty("Leader display name"),
                "leader_desc", ToolSupport.stringProperty("Leader description"),
                "enable_hitt", Map.of("type", "boolean", "default", false)),
                List.of("display_name", "team_desc", "leader_display_name", "leader_desc"));
    }

    private static Map<String, Object> spawnTeammateSchema() {
        return ToolSupport.schema(Map.of(
                "member_name", ToolSupport.stringProperty("Stable member identifier"),
                "display_name", ToolSupport.stringProperty("Human-readable member name"),
                "desc", ToolSupport.stringProperty("Member responsibility and expertise"),
                "prompt", ToolSupport.stringProperty("Initial instruction for this member")),
                List.of("member_name", "display_name", "desc"));
    }

    private static TeamDraft teamDraft(Map<String, Object> inputs) {
        return new TeamDraft(required(inputs, "display_name"), requiredRaw(inputs, "team_desc"),
                required(inputs, "leader_display_name"), requiredRaw(inputs, "leader_desc"),
                booleanValue(inputs.get("enable_hitt")));
    }

    private static MemberDraft memberDraft(Map<String, Object> inputs) {
        return new MemberDraft(required(inputs, "member_name"), required(inputs, "display_name"),
                requiredRaw(inputs, "desc"), text(inputs.get("prompt"), ""),
                text(inputs.get("model_name"), ""));
    }

    private static Map<String, Object> createTaskSchema() {
        Map<String, Object> task = ToolSupport.schema(Map.of(
                "title", ToolSupport.stringProperty("Task title"),
                "content", ToolSupport.stringProperty("Task description or instructions"),
                "task_id", ToolSupport.stringProperty("Optional custom task ID"),
                "assignee", ToolSupport.stringProperty("Optional member ID assigned to the task"),
                "dependencies", Map.of("type", "array", "items", Map.of("type", "string"),
                        "description", "Task IDs that must complete first")), List.of("title", "content"));
        return ToolSupport.schema(Map.of("tasks", Map.of("type", "array", "minItems", 1, "maxItems", 32,
                "items", task)), List.of("tasks"));
    }

    private static Map<String, Object> updateTaskSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("task_id", ToolSupport.stringProperty("Task ID, or * when cancelling all tasks"));
        properties.put("status", Map.of("type", "string", "enum", List.of("cancelled")));
        properties.put("title", ToolSupport.stringProperty("Replacement task title"));
        properties.put("content", ToolSupport.stringProperty("Replacement task content"));
        properties.put("assignee", ToolSupport.stringProperty("Replacement assignee member ID"));
        properties.put("add_blocked_by", Map.of("type", "array", "items", Map.of("type", "string")));
        return ToolSupport.schema(properties, List.of("task_id"));
    }

    private static Map<String, Object> viewTaskSchema() {
        return ToolSupport.schema(Map.of(
                "action", Map.of("type", "string", "enum", List.of("get", "list", "claimable")),
                "task_id", ToolSupport.stringProperty("Task ID used with action=get"),
                "status", ToolSupport.stringProperty("Optional task status filter")), List.of());
    }

    private static Map<String, Object> sendMessageSchema() {
        return ToolSupport.schema(Map.of(
                "to", Map.of("anyOf", List.of(
                        Map.of("type", "string"),
                        Map.of("type", "array", "items", Map.of("type", "string"), "minItems", 1)),
                        "description", "Member ID, list of member IDs, user, leader, or * for broadcast"),
                "content", ToolSupport.stringProperty("Message content with clear action guidance"),
                "summary", ToolSupport.stringProperty("Optional short message summary")),
                List.of("to", "content"));
    }

    private static MessageDraft messageDraft(Map<String, Object> inputs) {
        Object rawRecipients = inputs.get("to");
        List<String> recipients;
        boolean broadcast = "*".equals(text(rawRecipients, ""));
        if (rawRecipients instanceof Iterable<?> values) {
            recipients = stringList(values);
        } else {
            String recipient = required(inputs, "to");
            recipients = broadcast ? List.of() : List.of(recipient);
        }
        return new MessageDraft(recipients, requiredRaw(inputs, "content"),
                text(inputs.get("summary"), ""), broadcast);
    }

    private static List<TaskDraft> taskDrafts(Object value) {
        if (!(value instanceof List<?> raw) || raw.isEmpty() || raw.size() > 32) {
            throw new TeamToolException("INVALID_TEAM_TOOL_INPUT", "tasks must contain between 1 and 32 items");
        }
        List<TaskDraft> result = new ArrayList<>();
        for (Object item : raw) {
            if (!(item instanceof Map<?, ?> source)) {
                throw new TeamToolException("INVALID_TEAM_TOOL_INPUT", "each task must be an object");
            }
            Map<String, Object> task = stringMap(source);
            result.add(new TaskDraft(text(task.get("task_id"), ""), required(task, "title"),
                    requiredRaw(task, "content"), text(task.get("assignee"), ""),
                    stringList(task.get("dependencies"))));
        }
        return List.copyOf(result);
    }

    private static TaskUpdate taskUpdate(Map<String, Object> inputs) {
        String taskId = required(inputs, "task_id");
        boolean hasUpdate = inputs.containsKey("status") || inputs.containsKey("title")
                || inputs.containsKey("content") || inputs.containsKey("assignee")
                || inputs.containsKey("add_blocked_by");
        if (!hasUpdate) {
            throw new TeamToolException("INVALID_TEAM_TOOL_INPUT", "at least one task update is required");
        }
        return new TaskUpdate(taskId, text(inputs.get("status"), ""), optional(inputs, "title"),
                optionalRaw(inputs, "content"), optional(inputs, "assignee"),
                stringList(inputs.get("add_blocked_by")));
    }

    private static Object invoke(java.util.function.Supplier<Map<String, Object>> invocation) {
        try {
            return ToolSupport.success(invocation.get());
        } catch (TeamToolException error) {
            return ToolSupport.failure(error.code(), error.getMessage());
        } catch (RuntimeException error) {
            return ToolSupport.failure("TEAM_TOOL_FAILED", "Team tool operation failed");
        }
    }

    private static String required(Map<String, Object> values, String key) {
        String value = text(values.get(key), "");
        if (value.isEmpty()) {
            throw new TeamToolException("INVALID_TEAM_TOOL_INPUT", key + " is required");
        }
        return value;
    }

    private static String requiredRaw(Map<String, Object> values, String key) {
        Object raw = values.get(key);
        if (raw == null || String.valueOf(raw).isBlank()) {
            throw new TeamToolException("INVALID_TEAM_TOOL_INPUT", key + " is required");
        }
        return String.valueOf(raw);
    }

    private static String optional(Map<String, Object> values, String key) {
        return values.containsKey(key) ? text(values.get(key), "") : null;
    }

    private static String optionalRaw(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return values.containsKey(key) && value != null ? String.valueOf(value) : null;
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).strip();
    }

    private static boolean booleanValue(Object value) {
        return value instanceof Boolean bool ? bool : Boolean.parseBoolean(text(value, "false"));
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : values) {
            String text = text(item, "");
            if (!text.isEmpty() && !result.contains(text)) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, Object> stringMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
}
