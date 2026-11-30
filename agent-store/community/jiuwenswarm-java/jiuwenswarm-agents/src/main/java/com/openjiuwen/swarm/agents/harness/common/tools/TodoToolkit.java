/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.Paths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Todo toolkit for agent task tracking.
 *
 * <p>Provides {@code todo_create}, {@code todo_complete}, {@code todo_insert},
 * {@code todo_remove} tools that persist tasks to a markdown file under the
 * predefined session directory. Tools can be registered in the openJiuwen
 * Runner via {@link #getTools()}.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/todo_toolkits.py}.
 *
 * @since 0.2.5
 */
public class TodoToolkit {

    /**
     * Status of a todo task.
     *
     * <p>Mirrors Python {@code TaskStatus(str, Enum)}. The {@link #value}
     * field preserves the wire string used in the persisted markdown.
     */
    public enum TaskStatus {
        WAITING("waiting"),
        RUNNING("running"),
        COMPLETED("completed"),
        CANCELLED("cancelled");

        private final String value;

        TaskStatus(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        /**
         * Parse a status string into a {@link TaskStatus}.
         *
         * @param raw status text (may be {@code null})
         * @return the matching status, or {@code #WAITING} when unknown
         */
        public static TaskStatus fromString(String raw) {
            if (raw == null) {
                return WAITING;
            }
            String trimmed = raw.trim();
            for (TaskStatus s : values()) {
                if (s.value.equalsIgnoreCase(trimmed)) {
                    return s;
                }
            }
            return WAITING;
        }
    }

    /**
     * A single todo task entry.
     *
     * <p>Mirrors the Python {@code TodoTask(BaseModel)} dataclass. Plain POJO
     * with getters/setters (no Lombok).
     */
    public static final class TodoTask {
        private int idx;
        private String tasks;
        private TaskStatus status;
        private String result;

        public TodoTask() {
        }

        public TodoTask(int idx, String tasks, TaskStatus status, String result) {
            this.idx = idx;
            this.tasks = tasks == null ? "" : tasks;
            this.status = status == null ? TaskStatus.WAITING : status;
            this.result = result == null ? "" : result;
        }

        public int getIdx() {
            return idx;
        }

        public void setIdx(int idx) {
            this.idx = idx;
        }

        public String getTasks() {
            return tasks;
        }

        public void setTasks(String tasks) {
            this.tasks = tasks == null ? "" : tasks;
        }

        public TaskStatus getStatus() {
            return status;
        }

        public void setStatus(TaskStatus status) {
            this.status = status;
        }

        public String getResult() {
            return result;
        }

        public void setResult(String result) {
            this.result = result == null ? "" : result;
        }
    }

    /** Filename of the persisted todo list. */
    public static final String TODO_FILENAME = "todo.md";

    // Markdown line format: - [ ] 1. task | status  or  - [x] 1. task | status | result
    // parts[0]=task, parts[1]=status, parts[2]=result (optional)
    /** 至少 3 段才有 result */
    private static final int PARTS_MIN_COUNT_WITH_RESULT = 3;
    /** result 在 split("|") 后的索引 */
    private static final int PARTS_INDEX_RESULT = 2;

    // 按 session_id 分组的文件锁，防止并发任务对同一 todo.md 进行 read-modify-write 时丢失更新
    private static final Map<String, ReentrantLock> SESSION_LOCKS = new ConcurrentHashMap<>();
    private static final ReentrantLock META_LOCK = new ReentrantLock();

    private final String sessionId;
    private final Path todoDir;
    private final Path todoPath;

    /**
     * Initialize TodoToolkit for a session.
     *
     * @param sessionId Session/conversation identifier for scoping todo files.
     * @param todoDir   Optional custom directory. Defaults to
     *                  {@code agent/sessions/{sessionId}/}.
     */
    public TodoToolkit(String sessionId, Path todoDir) {
        this.sessionId = sessionId;
        Path dir = todoDir != null ? todoDir : Paths.getAgentSessionsDir().resolve(sessionId);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            // best-effort: directory creation failures will surface on save
        }
        this.todoDir = dir;
        this.todoPath = dir.resolve(TODO_FILENAME);
    }

    /**
     * Initialize TodoToolkit for a session using the default session directory.
     *
     * @param sessionId Session/conversation identifier for scoping todo files.
     */
    public TodoToolkit(String sessionId) {
        this(sessionId, null);
    }

    /**
     * Get the file-operation lock for the given session (thread-safe).
     *
     * @param sessionId session id
     * @return the per-session lock
     */
    private static ReentrantLock getSessionLock(String sessionId) {
        // Double-checked locking pattern against the meta lock to avoid creating
        // duplicate locks for the same session id.
        ReentrantLock existing = SESSION_LOCKS.get(sessionId);
        if (existing != null) {
            return existing;
        }
        META_LOCK.lock();
        try {
            return SESSION_LOCKS.computeIfAbsent(sessionId, k -> new ReentrantLock());
        } finally {
            META_LOCK.unlock();
        }
    }

    /**
     * Load tasks from the markdown file.
     *
     * @return the parsed tasks sorted by index (never {@code null})
     */
    private List<TodoTask> loadTasks() {
        if (!Files.exists(todoPath)) {
            return new ArrayList<>();
        }
        List<TodoTask> tasks = new ArrayList<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(todoPath, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return tasks;
        }
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            // Format: - [ ] 1. task | status  or  - [x] 1. task | status | result
            TaskStatus status;
            if (line.contains("[-]")) {
                status = TaskStatus.CANCELLED;
            } else {
                String lower = line.toLowerCase();
                boolean checked = lower.contains("[x]") || line.contains("[√]");
                status = checked ? TaskStatus.COMPLETED : TaskStatus.WAITING;
            }
            String result = "";
            // Split on '|' and trim each part
            String[] parts = line.split("\\|");
            List<String> trimmedParts = new ArrayList<>();
            for (String p : parts) {
                trimmedParts.add(p.trim());
            }
            if (trimmedParts.size() >= PARTS_MIN_COUNT_WITH_RESULT) {
                result = trimmedParts.get(PARTS_INDEX_RESULT);
            }
            // 解析行："- [ ] 1. xxx" / "- [x] 1. xxx"
            String rest = line
                    .replace("- [x]", "")
                    .replace("- [-]", "")
                    .replace("- [ ]", "")
                    .trim();
            int dot = rest.indexOf('.');
            if (dot >= 0) {
                String idxStr = rest.substring(0, dot).trim();
                String taskText = rest.substring(dot + 1);
                // drop | status | result
                int bar = taskText.indexOf('|');
                if (bar >= 0) {
                    taskText = taskText.substring(0, bar);
                }
                taskText = taskText.trim();
                try {
                    int idx = Integer.parseInt(idxStr);
                    tasks.add(new TodoTask(idx, taskText, status, result));
                } catch (NumberFormatException ex) {
                    // skip unparseable idx
                }
            }
        }
        tasks.sort(Comparator.comparingInt(TodoTask::getIdx));
        return tasks;
    }

    /**
     * Save tasks to the markdown file.
     *
     * @param tasks tasks to persist
     */
    private void saveTasks(List<TodoTask> tasks) {
        List<TodoTask> sorted = new ArrayList<>(tasks);
        sorted.sort(Comparator.comparingInt(TodoTask::getIdx));
        List<String> lines = new ArrayList<>();
        lines.add("# Todo List");
        lines.add("");
        for (TodoTask t : sorted) {
            String checkbox;
            if (t.getStatus() == TaskStatus.COMPLETED) {
                checkbox = "[x]";
            } else if (t.getStatus() == TaskStatus.CANCELLED) {
                checkbox = "[-]";
            } else {
                checkbox = "[ ]";
            }
            if (t.getResult() != null && !t.getResult().isEmpty()) {
                lines.add("- " + checkbox + " " + t.getIdx() + ". " + t.getTasks()
                        + " | " + t.getStatus().getValue() + " | " + t.getResult());
            } else {
                lines.add("- " + checkbox + " " + t.getIdx() + ". " + t.getTasks()
                        + " | " + t.getStatus().getValue());
            }
        }
        try {
            Files.createDirectories(todoDir);
            Files.write(todoPath, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            // best-effort; surface in logs but keep behavior consistent
        }
    }

    /**
     * Append the current todo list to a status message.
     *
     * @param message the status message
     * @return the message followed by the current todo list
     */
    private String appendTodoList(String message) {
        String current = todoList();
        return message + "\n\nCurrent todo list:\n" + current;
    }

    /**
     * Create a list of todo tasks. Fails if a todo list already exists.
     *
     * @param tasks List of task descriptions to create.
     * @return Status message (success or error) and current todo list.
     */
    public String todoCreate(List<String> tasks) {
        ReentrantLock lock = getSessionLock(sessionId);
        lock.lock();
        try {
            if (Files.exists(todoPath)) {
                return appendTodoList(
                        "Error: A todo list for session " + sessionId + " already exists."
                                + " Use todo_insert to add more tasks.");
            }
            List<TodoTask> todoTasks = new ArrayList<>();
            int i = 0;
            for (String t : tasks) {
                todoTasks.add(new TodoTask(i + 1, t, TaskStatus.WAITING, ""));
                i++;
            }
            saveTasks(todoTasks);
            return appendTodoList("Created " + todoTasks.size() + " todo tasks.");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Mark a task as completed and save a brief result.
     *
     * @param idx    1-based index of the task.
     * @param result Brief result or outcome of the task.
     * @return Status message and current todo list.
     */
    public String todoComplete(int idx, String result) {
        ReentrantLock lock = getSessionLock(sessionId);
        lock.lock();
        try {
            List<TodoTask> todoTasks = loadTasks();
            for (TodoTask t : todoTasks) {
                if (t.getIdx() == idx) {
                    t.setStatus(TaskStatus.COMPLETED);
                    t.setResult((result == null || result.isEmpty()) ? "done" : result);
                    saveTasks(todoTasks);
                    return appendTodoList("Task " + idx + " marked as completed.");
                }
            }
            return appendTodoList("Error: Task " + idx + " not found.");
        } finally {
            lock.unlock();
        }
    }

    /** Overload with default empty result. */
    public String todoComplete(int idx) {
        return todoComplete(idx, "");
    }

    /**
     * Insert new tasks at the given index. Existing tasks are shifted.
     *
     * @param idx   1-based index where to insert (tasks will start at this index).
     * @param tasks New task descriptions to insert.
     * @return Status message and current todo list.
     */
    public String todoInsert(int idx, List<String> tasks) {
        ReentrantLock lock = getSessionLock(sessionId);
        lock.lock();
        try {
            List<TodoTask> todoTasks = loadTasks();
            if (!Files.exists(todoPath)) {
                // 锁内直接创建，避免释放锁后被其他线程抢先
                List<TodoTask> newTasks = new ArrayList<>();
                int i = 0;
                for (String t : tasks) {
                    newTasks.add(new TodoTask(i + 1, t, TaskStatus.WAITING, ""));
                    i++;
                }
                saveTasks(newTasks);
                return appendTodoList("Created " + newTasks.size() + " todo tasks.");
            }
            List<TodoTask> newTasks = new ArrayList<>();
            int i = 0;
            for (String t : tasks) {
                newTasks.add(new TodoTask(i + idx, t, TaskStatus.WAITING, ""));
                i++;
            }
            // Shift existing tasks at or after idx
            for (TodoTask t : todoTasks) {
                if (t.getIdx() >= idx) {
                    t.setIdx(t.getIdx() + tasks.size());
                }
            }
            todoTasks.addAll(newTasks);
            todoTasks.sort(Comparator.comparingInt(TodoTask::getIdx));
            saveTasks(todoTasks);
            return appendTodoList("Inserted " + tasks.size() + " task(s) at index " + idx + ".");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Remove a task and renumber remaining tasks.
     *
     * @param idx 1-based index of the task to remove.
     * @return Status message and current todo list.
     */
    public String todoRemove(int idx) {
        ReentrantLock lock = getSessionLock(sessionId);
        lock.lock();
        try {
            List<TodoTask> todoTasks = loadTasks();
            boolean found = todoTasks.stream().anyMatch(t -> t.getIdx() == idx);
            if (!found) {
                return appendTodoList("Error: Task " + idx + " not found.");
            }
            List<TodoTask> remaining = new ArrayList<>();
            for (TodoTask t : todoTasks) {
                if (t.getIdx() != idx) {
                    remaining.add(t);
                }
            }
            // Renumber
            int i = 1;
            for (TodoTask t : remaining) {
                t.setIdx(i);
                i++;
            }
            saveTasks(remaining);
            return appendTodoList("Removed task " + idx + ".");
        } finally {
            lock.unlock();
        }
    }

    /**
     * List all current todo tasks.
     *
     * @return Formatted string of tasks.
     */
    public String todoList() {
        List<TodoTask> todoTasks = loadTasks();
        if (todoTasks.isEmpty()) {
            return "No todo tasks.";
        }
        List<String> lines = new ArrayList<>();
        for (TodoTask t : todoTasks) {
            String statusIcon = t.getStatus() == TaskStatus.COMPLETED ? "[x]" : "[ ]";
            String suffix = (t.getResult() != null && !t.getResult().isEmpty())
                    ? " | " + t.getResult()
                    : "";
            lines.add(statusIcon + " " + t.getIdx() + ". " + t.getTasks() + suffix);
        }
        return String.join("\n", lines);
    }

    /**
     * Return all todo tools for registration in the openJiuwen Runner.
     *
     * <p>Usage:
     * <pre>{@code
     * TodoToolkit toolkit = new TodoToolkit("abc123");
     * List<Tool> tools = toolkit.getTools();
     * Runner.resource_mgr.add_tool(tools);
     * for (Tool t : tools) {
     *     agent.ability_manager.add(t.getCard());
     * }
     * }</pre>
     *
     * @return List of {@link Tool} instances ({@link LocalFunction}) ready for
     *         Runner/agent registration.
     */
    public List<Tool> getTools() {
        return List.of(
                makeTool(
                        "todo_create",
                        "Create a list of todo tasks. Cannot be called when a todo list already exists. "
                                + "Use this to plan and track work. Pass a list of task descriptions.",
                        todoCreateSchema(),
                        inputs -> {
                            List<String> tasks = readStringList(inputs == null ? null : inputs.get("tasks"));
                            return todoCreate(tasks);
                        }),
                makeTool(
                        "todo_complete",
                        "Mark a task as completed and save a brief result.",
                        todoCompleteSchema(),
                        inputs -> {
                            int idx = readInt(inputs == null ? null : inputs.get("idx"));
                            Object resultObj = inputs == null ? null : inputs.get("result");
                            String result = resultObj == null ? "" : String.valueOf(resultObj);
                            return todoComplete(idx, result);
                        }),
                makeTool(
                        "todo_insert",
                        "Insert new tasks at the given index. Existing tasks are shifted.",
                        todoInsertSchema(),
                        inputs -> {
                            int idx = readInt(inputs == null ? null : inputs.get("idx"));
                            List<String> tasks = readStringList(inputs == null ? null : inputs.get("tasks"));
                            return todoInsert(idx, tasks);
                        }),
                makeTool(
                        "todo_remove",
                        "Remove a task by index. Remaining tasks are renumbered.",
                        todoRemoveSchema(),
                        inputs -> {
                            int idx = readInt(inputs == null ? null : inputs.get("idx"));
                            return todoRemove(idx);
                        }),
                makeTool(
                        "todo_list",
                        "List all current todo tasks with their status.",
                        todoListSchema(),
                        inputs -> todoList()));
    }

    // ------------------------------------------------------------------
    // Tool card schema builders (verbatim from Python input_params dicts)
    // ------------------------------------------------------------------

    private static Map<String, Object> todoCreateSchema() {
        Map<String, Object> tasksProp = new LinkedHashMap<>();
        tasksProp.put("type", "array");
        tasksProp.put("items", Map.of("type", "string"));
        tasksProp.put("description", "List of task descriptions to create");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("tasks", tasksProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", Collections.singletonList("tasks"));
        return schema;
    }

    private static Map<String, Object> todoCompleteSchema() {
        Map<String, Object> idxProp = new LinkedHashMap<>();
        idxProp.put("type", "integer");
        idxProp.put("description", "1-based index of the task to complete");

        Map<String, Object> resultProp = new LinkedHashMap<>();
        resultProp.put("type", "string");
        resultProp.put("description", "Brief result or outcome");
        resultProp.put("default", "");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("idx", idxProp);
        properties.put("result", resultProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", Collections.singletonList("idx"));
        return schema;
    }

    private static Map<String, Object> todoInsertSchema() {
        Map<String, Object> idxProp = new LinkedHashMap<>();
        idxProp.put("type", "integer");
        idxProp.put("description", "1-based index where to insert");

        Map<String, Object> tasksProp = new LinkedHashMap<>();
        tasksProp.put("type", "array");
        tasksProp.put("items", Map.of("type", "string"));
        tasksProp.put("description", "New task descriptions to insert");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("idx", idxProp);
        properties.put("tasks", tasksProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("idx", "tasks"));
        return schema;
    }

    private static Map<String, Object> todoRemoveSchema() {
        Map<String, Object> idxProp = new LinkedHashMap<>();
        idxProp.put("type", "integer");
        idxProp.put("description", "1-based index of the task to remove");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("idx", idxProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", Collections.singletonList("idx"));
        return schema;
    }

    private static Map<String, Object> todoListSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", new LinkedHashMap<>());
        return schema;
    }

    // ------------------------------------------------------------------
    // Tool factory
    // ------------------------------------------------------------------

    /**
     * Build a {@link LocalFunction} tool from a name, description, input
     * schema, and function.
     *
     * @param name        tool name
     * @param description tool description
     * @param inputParams input parameter schema
     * @param func        the function receiving the validated inputs
     * @return a {@link Tool} ready for registration
     */
    private static Tool makeTool(
            String name,
            String description,
            Map<String, Object> inputParams,
            java.util.function.Function<Map<String, Object>, Object> func) {
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .build();
        return new LocalFunction(card, func);
    }

    // ------------------------------------------------------------------
    // Input coercion helpers
    // ------------------------------------------------------------------

    /**
     * Read a string list from a tool input value. Accepts {@code null},
     * {@link List}, or a single value coerced to a one-element list.
     *
     * @param value raw input value
     * @return list of strings (never {@code null})
     */
    @SuppressWarnings("unchecked")
    private static List<String> readStringList(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                out.add(item == null ? "" : String.valueOf(item));
            }
            return out;
        }
        // Single value: treat as one-element list
        return new ArrayList<>(Collections.singletonList(String.valueOf(value)));
    }

    /**
     * Read an integer from a tool input value. Accepts {@code Number},
     * {@code String}, or {@code null}.
     *
     * @param value raw input value
     * @return the integer value, or {@code 0} when absent/unparseable
     */
    private static int readInt(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number num) {
            return num.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
