/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * User todos tool for JiuWenSwarm - Managing todo items per channel.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/user_todo_tool.py}.
 *
 * <p>The Python module exposes a single module-level {@code @tool}-decorated
 * function {@code user_todos} that is a process-wide singleton driven by
 * {@code contextvars.ContextVar} state (workspace dir, channel id, created_by).
 * In Java the function is a {@code public static} method annotated with
 * {@link ToolDefinition}; the {@code ContextVar} state becomes
 * {@link ThreadLocal}. {@link #getDecoratedTools()} returns the annotated
 * method for reflective registration, mirroring the Python
 * {@code get_decorated_tools()} list.
 *
 * <p><b>Stateless registration note:</b> the Python {@code @tool(..., stateless=True)}
 * flag means every agent must share this one registration under its bare id
 * rather than get an agent-qualified copy. That registration behavior is the
 * runner's responsibility; this class only provides the tool method and its
 * reflection handle.
 *
 * <p><b>Local types:</b> this module defines its own {@link UserTodoItem},
 * {@link UserTodoStatus}, and {@link UserTodoPriority} — distinct from the
 * agent-core {@code com.openjiuwen.harness.tools.TodoItem}/{@code TodoStatus}
 * used by the agent task todo rail. They are nested to avoid name clashes.
 *
 * @since 0.2.5
 */
public final class UserTodoTool {

    private UserTodoTool() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(UserTodoTool.class);

    private static volatile String globalWorkspaceDir = ".";
    private static final ThreadLocal<String> CTX_CHANNEL_ID =
            ThreadLocal.withInitial(() -> "default");
    private static final ThreadLocal<String> CTX_CREATED_BY =
            ThreadLocal.withInitial(() -> "");

    // ------------------------------------------------------------------
    // Enums (local to this module)
    // ------------------------------------------------------------------

    /** Todo status for user todos. Mirrors Python {@code TodoStatus(str, Enum)}. */
    public enum UserTodoStatus {
        PENDING("pending"),
        IN_PROGRESS("in_progress"),
        COMPLETED("completed"),
        CANCELLED("cancelled");

        private final String value;

        UserTodoStatus(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        /**
         * Parse a status string into a {@link UserTodoStatus}.
         *
         * @param raw status text (may be {@code null})
         * @return the matching status
         * @throws IllegalArgumentException when {@code raw} is not a known status
         */
        public static UserTodoStatus fromString(String raw) {
            if (raw == null) {
                throw new IllegalArgumentException("Unknown status: null");
            }
            String trimmed = raw.trim();
            for (UserTodoStatus s : values()) {
                if (s.value.equalsIgnoreCase(trimmed)) {
                    return s;
                }
            }
            throw new IllegalArgumentException("Unknown status: " + raw);
        }
    }

    /** Todo priority for user todos. Mirrors Python {@code TodoPriority(str, Enum)}. */
    public enum UserTodoPriority {
        HIGH("high"),
        MEDIUM("medium"),
        LOW("low");

        private final String value;

        UserTodoPriority(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        /**
         * Parse a priority string into a {@link UserTodoPriority}.
         *
         * @param raw priority text (may be {@code null})
         * @return the matching priority
         * @throws IllegalArgumentException when {@code raw} is not a known priority
         */
        public static UserTodoPriority fromString(String raw) {
            if (raw == null) {
                throw new IllegalArgumentException("Unknown priority: null");
            }
            String trimmed = raw.trim();
            for (UserTodoPriority p : values()) {
                if (p.value.equalsIgnoreCase(trimmed)) {
                    return p;
                }
            }
            throw new IllegalArgumentException("Unknown priority: " + raw);
        }
    }

    // ------------------------------------------------------------------
    // Params dataclass (POJO, no Lombok)
    // ------------------------------------------------------------------

    /**
     * Parameters for the {@code user_todos} tool.
     *
     * <p>Mirrors Python {@code @dataclass UserTodosParams}.
     */
    public static final class UserTodosParams {
        private String action;
        private String channelId;
        private String todoId;
        private String title;
        private String status;
        private String priority;
        private String dueAt;
        private String remindAt;
        private String createdBy;
        private String description;
        private String query;

        public UserTodosParams() {
        }

        public UserTodosParams(String action) {
            this.action = action;
        }

        public String getAction() {
            return action;
        }

        public void setAction(String action) {
            this.action = action;
        }

        public String getChannelId() {
            return channelId;
        }

        public void setChannelId(String channelId) {
            this.channelId = channelId;
        }

        public String getTodoId() {
            return todoId;
        }

        public void setTodoId(String todoId) {
            this.todoId = todoId;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getPriority() {
            return priority;
        }

        public void setPriority(String priority) {
            this.priority = priority;
        }

        public String getDueAt() {
            return dueAt;
        }

        public void setDueAt(String dueAt) {
            this.dueAt = dueAt;
        }

        public String getRemindAt() {
            return remindAt;
        }

        public void setRemindAt(String remindAt) {
            this.remindAt = remindAt;
        }

        public String getCreatedBy() {
            return createdBy;
        }

        public void setCreatedBy(String createdBy) {
            this.createdBy = createdBy;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public String getQuery() {
            return query;
        }

        public void setQuery(String query) {
            this.query = query;
        }
    }

    // ------------------------------------------------------------------
    // TodoItem dataclass (POJO, no Lombok) — local to this module
    // ------------------------------------------------------------------

    /**
     * A user todo item.
     *
     * <p>Mirrors the Python {@code @dataclass TodoItem} in
     * {@code user_todo_tool.py}. This is intentionally a separate type from the
     * agent-core {@code com.openjiuwen.harness.tools.TodoItem} (which models
     * agent task todos, not user personal todos).
     */
    public static final class UserTodoItem {
        private String id;
        private String title;
        private UserTodoStatus status;
        private UserTodoPriority priority;
        private String dueAt;
        private String remindAt;
        private String createAt;
        private String updateAt;
        private String createdBy;
        private String description;

        public UserTodoItem() {
            this.status = UserTodoStatus.PENDING;
            this.priority = UserTodoPriority.MEDIUM;
            this.createAt = nowIsoUtc();
            this.updateAt = this.createAt;
            this.description = "";
        }

        public UserTodoItem(
                String id,
                String title,
                UserTodoStatus status,
                UserTodoPriority priority,
                String dueAt,
                String remindAt,
                String createAt,
                String updateAt,
                String createdBy,
                String description) {
            this.id = id;
            this.title = title == null ? "" : title;
            this.status = status == null ? UserTodoStatus.PENDING : status;
            this.priority = priority == null ? UserTodoPriority.MEDIUM : priority;
            this.dueAt = dueAt;
            this.remindAt = remindAt;
            this.createAt = createAt == null ? nowIsoUtc() : createAt;
            this.updateAt = updateAt == null ? nowIsoUtc() : updateAt;
            this.createdBy = createdBy;
            this.description = description == null ? "" : description;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public UserTodoStatus getStatus() {
            return status;
        }

        public void setStatus(UserTodoStatus status) {
            this.status = status;
        }

        public UserTodoPriority getPriority() {
            return priority;
        }

        public void setPriority(UserTodoPriority priority) {
            this.priority = priority;
        }

        public String getDueAt() {
            return dueAt;
        }

        public void setDueAt(String dueAt) {
            this.dueAt = dueAt;
        }

        public String getRemindAt() {
            return remindAt;
        }

        public void setRemindAt(String remindAt) {
            this.remindAt = remindAt;
        }

        public String getCreateAt() {
            return createAt;
        }

        public void setCreateAt(String createAt) {
            this.createAt = createAt;
        }

        public String getUpdateAt() {
            return updateAt;
        }

        public void setUpdateAt(String updateAt) {
            this.updateAt = updateAt;
        }

        public String getCreatedBy() {
            return createdBy;
        }

        public void setCreatedBy(String createdBy) {
            this.createdBy = createdBy;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description == null ? "" : description;
        }

        /** Serialize to a map. Mirrors Python {@code to_dict}. */
        public Map<String, Object> toDict() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("title", title);
            out.put("status", status == null ? null : status.getValue());
            out.put("priority", priority == null ? null : priority.getValue());
            out.put("due_at", dueAt);
            out.put("remind_at", remindAt);
            out.put("create_at", createAt);
            out.put("update_at", updateAt);
            out.put("created_by", createdBy);
            out.put("description", description);
            return out;
        }

        /**
         * Deserialize from a map. Mirrors Python {@code from_dict}.
         *
         * @param data source map (may be {@code null})
         * @return the constructed item
         */
        @SuppressWarnings("unchecked")
        public static UserTodoItem fromDict(Map<String, Object> data) {
            if (data == null) {
                data = new LinkedHashMap<>();
            }
            Object idObj = data.get("id");
            String id = idObj == null ? shortUuid() : String.valueOf(idObj);
            Object titleObj = data.get("title");
            String title = titleObj == null ? "" : String.valueOf(titleObj);
            UserTodoStatus status;
            try {
                Object statusObj = data.get("status");
                status = statusObj == null ? UserTodoStatus.PENDING : UserTodoStatus.fromString(String.valueOf(statusObj));
            } catch (IllegalArgumentException e) {
                status = UserTodoStatus.PENDING;
            }
            UserTodoPriority priority;
            try {
                Object priorityObj = data.get("priority");
                priority = priorityObj == null ? UserTodoPriority.MEDIUM : UserTodoPriority.fromString(String.valueOf(priorityObj));
            } catch (IllegalArgumentException e) {
                priority = UserTodoPriority.MEDIUM;
            }
            Object dueAtObj = data.get("due_at");
            Object remindAtObj = data.get("remind_at");
            Object createAtObj = data.get("create_at");
            Object updateAtObj = data.get("update_at");
            Object createdByObj = data.get("created_by");
            Object descriptionObj = data.get("description");

            String createAt = createAtObj == null ? nowIsoUtc() : String.valueOf(createAtObj);
            String updateAt = updateAtObj == null ? nowIsoUtc() : String.valueOf(updateAtObj);
            String description = descriptionObj == null ? "" : String.valueOf(descriptionObj);

            return new UserTodoItem(
                    id,
                    title,
                    status,
                    priority,
                    dueAtObj == null ? null : String.valueOf(dueAtObj),
                    remindAtObj == null ? null : String.valueOf(remindAtObj),
                    createAt,
                    updateAt,
                    createdByObj == null ? null : String.valueOf(createdByObj),
                    description);
        }
    }

    // ------------------------------------------------------------------
    // Global state setters (Python ContextVar -> ThreadLocal)
    // ------------------------------------------------------------------

    /**
     * Set the global workspace directory.
     *
     * @param workspaceDir workspace directory
     */
    public static void setGlobalWorkspaceDir(String workspaceDir) {
        globalWorkspaceDir = workspaceDir == null ? "." : workspaceDir;
    }

    /**
     * Set the channel id for the {@code user_todos} tool (per-thread).
     *
     * <p>Translates Python {@code set_global_channel_id}, which sets a
     * {@code contextvars.ContextVar}. In Java the value is scoped to the
     * current thread via {@link ThreadLocal}.
     *
     * @param channelId channel id
     */
    public static void setGlobalChannelId(String channelId) {
        CTX_CHANNEL_ID.set(channelId == null ? "default" : channelId);
    }

    /**
     * Set the created_by for the {@code user_todos} tool (per-thread).
     *
     * <p>Translates Python {@code set_global_created_by}, which sets a
     * {@code contextvars.ContextVar}. In Java the value is scoped to the
     * current thread via {@link ThreadLocal}.
     *
     * @param createdBy creator identifier
     */
    public static void setGlobalCreatedBy(String createdBy) {
        CTX_CREATED_BY.set(createdBy == null ? "" : createdBy);
    }

    // ------------------------------------------------------------------
    // Path helpers
    // ------------------------------------------------------------------

    /**
     * Get the todos directory path.
     *
     * @return the todos directory path string
     */
    private static String getTodosDir() {
        return Path.of(globalWorkspaceDir, "memory", "user_todos").toString();
    }

    /**
     * Remove path separators and special characters to prevent path traversal.
     *
     * @param rawId raw channel id
     * @return sanitized channel id
     */
    private static String sanitizeChannelId(String rawId) {
        if (rawId == null) {
            return "";
        }
        return rawId.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    /**
     * Get the todos file path for a specific channel.
     *
     * @param channelId channel id (may be {@code null} to fall back to the
     *                 thread-local channel id)
     * @return the todos file path string
     */
    private static String getTodosFilePath(String channelId) {
        String cid = (channelId != null) ? channelId : CTX_CHANNEL_ID.get();
        String safeCid = sanitizeChannelId(cid);
        String todosDir = getTodosDir();
        return Path.of(todosDir, safeCid + ".md").toString();
    }

    // ------------------------------------------------------------------
    // Markdown (YAML frontmatter) parsing / serialization
    // ------------------------------------------------------------------

    // Pattern matching one todo block: --- frontmatter --- body, stopping at
    // the next --- or end of content. Mirrors the Python regex.
    private static final Pattern TODO_PATTERN = Pattern.compile(
            "^---\\s*\\n(.*?)\\n---\\s*\\n(.*?)(?=^---\\s*\\n|\\Z)",
            Pattern.MULTILINE | Pattern.DOTALL);

    /**
     * Parse todos from a markdown file with YAML frontmatter.
     *
     * @param filePath path to the todos markdown file
     * @return parsed todos (never {@code null})
     */
    private static List<UserTodoItem> parseTodosFile(String filePath) {
        List<UserTodoItem> todos = new ArrayList<>();
        Path path = Path.of(filePath);
        if (!Files.exists(path)) {
            return todos;
        }
        String content;
        try {
            content = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return todos;
        }
        Matcher matcher = TODO_PATTERN.matcher(content);
        while (matcher.find()) {
            String frontmatter = matcher.group(1);
            String body = matcher.group(2).strip();
            Map<String, Object> todoData = new LinkedHashMap<>();
            for (String line : frontmatter.split("\n", -1)) {
                int colon = line.indexOf(':');
                if (colon >= 0) {
                    String key = line.substring(0, colon).strip();
                    String value = line.substring(colon + 1).strip();
                    todoData.put(key, value);
                }
            }
            if (!body.isEmpty()) {
                todoData.put("description", body);
            }
            if (todoData.get("id") != null && !String.valueOf(todoData.get("id")).isEmpty()) {
                try {
                    todos.add(UserTodoItem.fromDict(todoData));
                } catch (Exception e) {
                    LOG.warn("Failed to parse todo item: {}", e.getMessage());
                }
            }
        }
        return todos;
    }

    /**
     * Serialize a todo item to markdown with YAML frontmatter.
     *
     * @param todo todo item
     * @return markdown text
     */
    private static String serializeTodoItem(UserTodoItem todo) {
        List<String> lines = new ArrayList<>();
        lines.add("---");
        lines.add("id: " + todo.getId());
        lines.add("title: " + todo.getTitle());
        lines.add("status: " + (todo.getStatus() == null ? "" : todo.getStatus().getValue()));
        lines.add("priority: " + (todo.getPriority() == null ? "" : todo.getPriority().getValue()));
        lines.add("due_at: " + (todo.getDueAt() == null ? "" : todo.getDueAt()));
        lines.add("remind_at: " + (todo.getRemindAt() == null ? "" : todo.getRemindAt()));
        lines.add("create_at: " + (todo.getCreateAt() == null ? "" : todo.getCreateAt()));
        lines.add("update_at: " + (todo.getUpdateAt() == null ? "" : todo.getUpdateAt()));
        lines.add("created_by: " + (todo.getCreatedBy() == null ? "" : todo.getCreatedBy()));
        lines.add("---");
        if (todo.getDescription() != null && !todo.getDescription().isEmpty()) {
            lines.add(todo.getDescription());
        }
        lines.add("");
        return String.join("\n", lines);
    }

    /**
     * Write todos to a markdown file.
     *
     * @param filePath path to the todos markdown file
     * @param todos    todos to write
     */
    private static void writeTodosFile(String filePath, List<UserTodoItem> todos) {
        Path path = Path.of(filePath);
        Path parent = path.getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            // best-effort; write will surface the failure
        }
        StringBuilder content = new StringBuilder("# User Todos\n\n");
        for (UserTodoItem todo : todos) {
            content.append(serializeTodoItem(todo));
        }
        try {
            Files.writeString(path, content.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // best-effort
        }
    }

    // ------------------------------------------------------------------
    // Tool: user_todos
    // ------------------------------------------------------------------

    /**
     * Manage the user's per-channel todo list. Each channel has an isolated todo list.
     *
     * <p>Proactively invoke when the user mentions future arrangements or plans.
     *
     * <p><b>NOTE:</b> This is the user's personal todo tool — do NOT use it for
     * internal agent task planning (use {@code todo_create}/{@code todo_insert}
     * for internal task tracking).
     *
     * <p>Args (passed via the params object):
     * <ul>
     *   <li>{@code action}: Operation type, one of: list, get, create, update, delete, search</li>
     *   <li>{@code channel_id}: Channel ID for per-channel isolation (defaults to global channel_id)</li>
     *   <li>{@code todo_id}: Todo item ID (for get, update, delete)</li>
     *   <li>{@code title}: Todo title (for create, update)</li>
     *   <li>{@code status}: Status (pending, in_progress, completed, cancelled)</li>
     *   <li>{@code priority}: Priority (high, medium, low)</li>
     *   <li>{@code due_at}: Due time (ISO format)</li>
     *   <li>{@code remind_at}: Reminder time (ISO format)</li>
     *   <li>{@code created_by}: Creator</li>
     *   <li>{@code description}: Detailed description</li>
     *   <li>{@code query}: Search keyword (for search action)</li>
     * </ul>
     *
     * @param params todo operation parameters (accepts a map for convenience)
     * @return operation result dict
     */
    @ToolDefinition(
            name = "user_todos",
            description = "Manage the user's personal todo items and schedule (meetings, reminders, plans). "
                    + "Proactively invoke when the user mentions future arrangements or plans. "
                    + "NOTE: This is the user's personal todo tool — do NOT use it for internal agent "
                    + "task planning (use todo_create/todo_insert for internal task tracking)."
    )
    public static Map<String, Object> userTodos(Object params) {
        UserTodosParams p;
        if (params instanceof UserTodosParams userTodosParams) {
            p = userTodosParams;
        } else if (params instanceof Map<?, ?> map) {
            p = paramsFromMap(map);
        } else {
            p = new UserTodosParams();
        }
        return handleUserTodos(p);
    }

    /**
     * Overload accepting a typed params object.
     *
     * @param params typed params
     * @return operation result dict
     */
    public static Map<String, Object> userTodos(UserTodosParams params) {
        return handleUserTodos(params == null ? new UserTodosParams() : params);
    }

    /**
     * Build a {@link UserTodosParams} from a map, copying only known keys.
     *
     * <p>Mirrors Python
     * {@code UserTodosParams(**{k: v for k, v in params.items() if k in UserTodosParams.__dataclass_fields__})}.
     *
     * @param map source map (may be {@code null})
     * @return the params object
     */
    @SuppressWarnings("unchecked")
    private static UserTodosParams paramsFromMap(Map<?, ?> map) {
        UserTodosParams p = new UserTodosParams();
        if (map == null) {
            return p;
        }
        // Treat the map as Map<String,Object> by copying through Object access.
        Object action = mapGet(map, "action");
        if (action != null) {
            p.setAction(String.valueOf(action));
        }
        Object channelId = mapGet(map, "channel_id");
        if (channelId != null) {
            p.setChannelId(String.valueOf(channelId));
        }
        Object todoId = mapGet(map, "todo_id");
        if (todoId != null) {
            p.setTodoId(String.valueOf(todoId));
        }
        Object title = mapGet(map, "title");
        if (title != null) {
            p.setTitle(String.valueOf(title));
        }
        Object status = mapGet(map, "status");
        if (status != null) {
            p.setStatus(String.valueOf(status));
        }
        Object priority = mapGet(map, "priority");
        if (priority != null) {
            p.setPriority(String.valueOf(priority));
        }
        Object dueAt = mapGet(map, "due_at");
        if (dueAt != null) {
            p.setDueAt(String.valueOf(dueAt));
        }
        Object remindAt = mapGet(map, "remind_at");
        if (remindAt != null) {
            p.setRemindAt(String.valueOf(remindAt));
        }
        Object createdBy = mapGet(map, "created_by");
        if (createdBy != null) {
            p.setCreatedBy(String.valueOf(createdBy));
        }
        Object description = mapGet(map, "description");
        if (description != null) {
            p.setDescription(String.valueOf(description));
        }
        Object query = mapGet(map, "query");
        if (query != null) {
            p.setQuery(String.valueOf(query));
        }
        return p;
    }

    /**
     * Get a value from a wildcard-capture map without invoking
     * {@code getOrDefault} (which is not callable on {@code Map<?,?>}).
     */
    private static Object mapGet(Map<?, ?> map, String key) {
        Object v = map.get(key);
        return v;
    }

    /**
     * 处理用户待办事项的核心逻辑.
     *
     * @param params 用户待办事项参数封装
     * @return 操作结果字典
     */
    private static Map<String, Object> handleUserTodos(UserTodosParams params) {
        try {
            String cid = (params.getChannelId() != null) ? params.getChannelId() : CTX_CHANNEL_ID.get();
            String filePath = getTodosFilePath(cid);
            String action = params.getAction();

            if ("list".equals(action)) {
                List<UserTodoItem> todos = parseTodosFile(filePath);
                List<Map<String, Object>> todoDicts = new ArrayList<>();
                for (UserTodoItem t : todos) {
                    todoDicts.add(t.toDict());
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("channel_id", cid);
                result.put("todos", todoDicts);
                result.put("count", todos.size());
                return result;
            } else if ("get".equals(action)) {
                if (params.getTodoId() == null || params.getTodoId().isEmpty()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "todo_id is required for get action");
                    return r;
                }
                List<UserTodoItem> todos = parseTodosFile(filePath);
                UserTodoItem todo = null;
                for (UserTodoItem t : todos) {
                    if (t.getId() != null && t.getId().equals(params.getTodoId())) {
                        todo = t;
                        break;
                    }
                }
                if (todo == null) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "Todo not found: " + params.getTodoId());
                    return r;
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("todo", todo.toDict());
                return result;
            } else if ("create".equals(action)) {
                if (params.getTitle() == null || params.getTitle().isEmpty()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "title is required for create action");
                    return r;
                }
                List<UserTodoItem> todos = parseTodosFile(filePath);

                String finalRemindAt = params.getRemindAt();
                if (params.getDueAt() != null && !params.getDueAt().isEmpty()
                        && (finalRemindAt == null || finalRemindAt.isEmpty())) {
                    try {
                        OffsetDateTime dueTime = OffsetDateTime.parse(params.getDueAt());
                        OffsetDateTime remindTime = dueTime.minus(5, ChronoUnit.MINUTES);
                        finalRemindAt = remindTime.toString();
                    } catch (DateTimeParseException ex) {
                        finalRemindAt = "";
                    }
                }

                UserTodoStatus status = UserTodoStatus.PENDING;
                if (params.getStatus() != null && !params.getStatus().isEmpty()) {
                    try {
                        status = UserTodoStatus.fromString(params.getStatus());
                    } catch (IllegalArgumentException ex) {
                        status = UserTodoStatus.PENDING;
                    }
                }
                UserTodoPriority priority = UserTodoPriority.MEDIUM;
                if (params.getPriority() != null && !params.getPriority().isEmpty()) {
                    try {
                        priority = UserTodoPriority.fromString(params.getPriority());
                    } catch (IllegalArgumentException ex) {
                        priority = UserTodoPriority.MEDIUM;
                    }
                }
                String createdBy = (params.getCreatedBy() != null && !params.getCreatedBy().isEmpty())
                        ? params.getCreatedBy()
                        : CTX_CREATED_BY.get();
                String description = (params.getDescription() != null) ? params.getDescription() : "";

                UserTodoItem newTodo = new UserTodoItem(
                        shortUuid(),
                        params.getTitle(),
                        status,
                        priority,
                        params.getDueAt(),
                        finalRemindAt,
                        nowIsoUtc(),
                        nowIsoUtc(),
                        createdBy,
                        description);

                todos.add(newTodo);
                writeTodosFile(filePath, todos);

                LOG.info("Created todo: {} in channel {}", newTodo.getId(), cid);

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("todo", newTodo.toDict());
                result.put("message", "Todo created: " + params.getTitle());
                return result;
            } else if ("update".equals(action)) {
                if (params.getTodoId() == null || params.getTodoId().isEmpty()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "todo_id is required for update action");
                    return r;
                }
                List<UserTodoItem> todos = parseTodosFile(filePath);
                UserTodoItem todo = null;
                for (UserTodoItem t : todos) {
                    if (t.getId() != null && t.getId().equals(params.getTodoId())) {
                        todo = t;
                        break;
                    }
                }
                if (todo == null) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "Todo not found: " + params.getTodoId());
                    return r;
                }
                if (params.getTitle() != null) {
                    todo.setTitle(params.getTitle());
                }
                if (params.getStatus() != null) {
                    todo.setStatus(UserTodoStatus.fromString(params.getStatus()));
                }
                if (params.getPriority() != null) {
                    todo.setPriority(UserTodoPriority.fromString(params.getPriority()));
                }
                if (params.getDueAt() != null) {
                    todo.setDueAt(params.getDueAt());
                }
                if (params.getRemindAt() != null) {
                    todo.setRemindAt(params.getRemindAt());
                }
                if (params.getCreatedBy() != null) {
                    todo.setCreatedBy(params.getCreatedBy());
                }
                if (params.getDescription() != null) {
                    todo.setDescription(params.getDescription());
                }

                todo.setUpdateAt(nowIsoUtc());

                writeTodosFile(filePath, todos);

                LOG.info("Updated todo: {} in channel {}", params.getTodoId(), cid);

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("todo", todo.toDict());
                result.put("message", "Todo updated: " + todo.getTitle());
                return result;
            } else if ("delete".equals(action)) {
                if (params.getTodoId() == null || params.getTodoId().isEmpty()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "todo_id is required for delete action");
                    return r;
                }
                List<UserTodoItem> todos = parseTodosFile(filePath);
                UserTodoItem todo = null;
                for (UserTodoItem t : todos) {
                    if (t.getId() != null && t.getId().equals(params.getTodoId())) {
                        todo = t;
                        break;
                    }
                }
                if (todo == null) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "Todo not found: " + params.getTodoId());
                    return r;
                }
                List<UserTodoItem> remaining = new ArrayList<>();
                for (UserTodoItem t : todos) {
                    if (t.getId() == null || !t.getId().equals(params.getTodoId())) {
                        remaining.add(t);
                    }
                }
                writeTodosFile(filePath, remaining);

                LOG.info("Deleted todo: {} from channel {}", params.getTodoId(), cid);

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("message", "Todo deleted: " + todo.getTitle());
                return result;
            } else if ("search".equals(action)) {
                if (params.getQuery() == null || params.getQuery().isEmpty()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("success", false);
                    r.put("error", "query is required for search action");
                    return r;
                }
                List<UserTodoItem> todos = parseTodosFile(filePath);
                String queryLower = params.getQuery().toLowerCase();

                List<UserTodoItem> matched = new ArrayList<>();
                for (UserTodoItem t : todos) {
                    String title = t.getTitle() == null ? "" : t.getTitle().toLowerCase();
                    String desc = t.getDescription() == null ? "" : t.getDescription().toLowerCase();
                    if (title.contains(queryLower) || desc.contains(queryLower)) {
                        matched.add(t);
                    }
                }

                List<Map<String, Object>> matchedDicts = new ArrayList<>();
                for (UserTodoItem t : matched) {
                    matchedDicts.add(t.toDict());
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("success", true);
                result.put("channel_id", cid);
                result.put("query", params.getQuery());
                result.put("todos", matchedDicts);
                result.put("count", matched.size());
                return result;
            } else {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("success", false);
                r.put("error", "Unknown action: " + action
                        + ". Valid actions: list, get, create, update, delete, search");
                return r;
            }
        } catch (Exception e) {
            LOG.error("user_todos failed: {}", e.getMessage(), e);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("success", false);
            r.put("error", String.valueOf(e.getMessage()));
            return r;
        }
    }

    // ------------------------------------------------------------------
    // getDecoratedTools — mirrors Python get_decorated_tools()
    // ------------------------------------------------------------------

    /**
     * 获取使用 @ToolDefinition 装饰器的工具列表.
     *
     * <p>Translates Python {@code get_decorated_tools}, which returns the list of
     * {@code @tool}-decorated callables. In Java the decorated units are the
     * annotated {@link java.lang.reflect.Method}s, so this returns the
     * {@code userTodos} method for reflective registration.
     *
     * @return the tool method annotated with {@link ToolDefinition}
     */
    public static List<java.lang.reflect.Method> getDecoratedTools() {
        try {
            return List.of(
                    UserTodoTool.class.getMethod("userTodos", Object.class));
        } catch (NoSuchMethodException e) {
            LOG.error("Failed to enumerate user todo tools", e);
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /**
     * Return the current UTC instant as an ISO-8601 string, mirroring Python's
     * {@code datetime.now(timezone.utc).isoformat()}.
     */
    private static String nowIsoUtc() {
        return Instant.now().atOffset(ZoneOffset.UTC).toString();
    }

    /**
     * Return a short 8-char UUID prefix, mirroring Python's
     * {@code str(uuid.uuid4())[:8]}.
     */
    private static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
