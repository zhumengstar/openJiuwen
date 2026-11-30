/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.tools.DaJson;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 待办进度事件：core 待办工具（todo_*，承接原版 agent_todo）每次改动后，把本会话完整待办清单写成一条
 * {@code todo_update} 流事件，DaEventTranslator 原样转给前端进度面板（TodoPanel）。
 *
 * <p>core 的待办存在 TaskPlanningRail 私有的存储里，工具结果只回一句文字说明（todo_create 列出新建条目的
 * id 与内容），读不到整份清单。这里按工具入参与结果在进程内跟踪每个会话的清单：todo_create 整体替换，
 * todo_modify 按 action 增删改，todo_list / todo_get 用查到的条目校正。引擎重启后，直到下一次
 * todo_create 或 todo_list，清单可能不全。</p>
 *
 * <p>优先级 {@value #PRIORITY}，在 DaToolResultJsonRail（110）之后：工具结果可能已是 JSON 文本，按文本解析。</p>
 *
 * <p>载荷沿用原版 agent_todo 的事件形状：{@code todos} 为逐行文本（"⬜ [id] 内容 (pending)"，图标
 * ⬜ / 🔄 / ✅，已取消的不列出），{@code action=bulk_set} 表示整份替换——前端按此正则解析。</p>
 *
 * @since 0.1.3
 */
public class TodoProgressRail extends AgentRail {
    /** 在其余 after-tool rail 之后（高者先跑）。 */
    public static final int PRIORITY = 3;

    /** 写给流的事件类型（DaEventTranslator 按此转成前端事件）。 */
    public static final String CHUNK_TYPE = "todo_update";

    private static final int MAX_SESSIONS = 1024;

    private static final String STATUS_PENDING = "pending";

    private static final String STATUS_IN_PROGRESS = "in_progress";

    private static final String STATUS_COMPLETED = "completed";

    private static final String STATUS_CANCELLED = "cancelled";

    /** core todo_create 结果行："  [→] task_id: ID , content: 内容 (model: x)"。 */
    private static final Pattern CREATED_LINE = Pattern.compile(
            "\\[(.{1,2})]\\s+task_id:\\s*(\\S+)\\s*,\\s*content:\\s*(.*?)(?:\\s+\\(model: [^)]*\\))?\\s*$",
            Pattern.MULTILINE);

    private static final Map<String, String> ICONS = Map.of(STATUS_PENDING, "⬜", STATUS_IN_PROGRESS, "🔄",
            STATUS_COMPLETED, "✅");

    // 已处理过的工具调用 id，跨实例共用（单例与工厂各注册一份）；满了整体清空，只为挡住同一调用的重复回调
    private static final java.util.Set<String> SEEN_CALL_IDS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final Map<String, List<Map<String, String>>> todosBySession = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, List<Map<String, String>>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    /**
     * 创建 rail。
     */
    public TodoProgressRail() {
        setPriority(PRIORITY);
    }

    /**
     * 工具调用后：待办工具改动了清单时写出 todo_update 流事件。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        AgentSessionApi session = ctx.getSession();
        if (session == null || session.getSessionId() == null || !(ctx.getInputs() instanceof ToolCallInputs inputs)
                || inputs.getToolName() == null || !inputs.getToolName().startsWith("todo_")) {
            return;
        }
        Optional<Map<?, ?>> result = successData(inputs.getToolResult());
        if (result.isEmpty() || !firstTimeSeen(inputs)) {
            return;
        }
        Optional<String> lines = apply(session.getSessionId(), inputs.getToolName(),
                DaJson.argsMap(inputs.getToolArgs()), result.get());
        lines.ifPresent(text -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("todos", text);
            payload.put("action", "bulk_set");
            session.writeStream(new OutputSchema(CHUNK_TYPE, 0, payload));
        });
    }

    // 同一次工具调用只处理一次：并发任务的同名 agent 并存时回调会重复触发（插入会插成多份）
    private static boolean firstTimeSeen(final ToolCallInputs inputs) {
        if (!(inputs.getToolCall() instanceof com.openjiuwen.core.foundation.llm.schema.ToolCall call)
                || call.getId() == null || call.getId().isBlank()) {
            return true;
        }
        if (SEEN_CALL_IDS.size() > MAX_SESSIONS * 8) {
            SEEN_CALL_IDS.clear();
        }
        return SEEN_CALL_IDS.add(call.getId());
    }

    /**
     * 按一次待办工具调用更新会话清单。
     *
     * @param sessionId 会话 id
     * @param toolName 工具名（todo_*）
     * @param args 工具入参
     * @param result 工具结果数据
     * @return 清单有变化且不为空时的逐行文本
     */
    Optional<String> apply(final String sessionId, final String toolName, final Map<?, ?> args,
            final Map<?, ?> result) {
        synchronized (todosBySession) {
            List<Map<String, String>> before = todosBySession.getOrDefault(sessionId, List.of());
            List<Map<String, String>> after = switch (toolName) {
                case "todo_create" -> created(result, args);
                case "todo_modify" -> modified(copy(before), args, text(result.get("message")));
                case "todo_list" -> merged(copy(before), result.get("tasks"));
                case "todo_get" -> merged(copy(before), List.of(result.get("todo")));
                default -> before;
            };
            if (after.equals(before)) {
                return Optional.empty();
            }
            todosBySession.put(sessionId, after);
            String lines = render(after);
            return lines.isEmpty() ? Optional.empty() : Optional.of(lines);
        }
    }

    private static List<Map<String, String>> created(final Map<?, ?> result, final Map<?, ?> args) {
        List<Map<String, String>> todos = new ArrayList<>();
        Matcher matcher = CREATED_LINE.matcher(text(result.get("message")));
        while (matcher.find()) {
            todos.add(item(matcher.group(2), matcher.group(3), statusOfIcon(matcher.group(1))));
        }
        if (todos.isEmpty() && args.get("tasks") instanceof List<?> tasks) {
            // 结果里取不到条目时退回入参：core 把第一条置为进行中、其余待办
            for (Object task : tasks) {
                if (task instanceof Map<?, ?> map) {
                    todos.add(item(text(map.get("id")), text(map.get("content")),
                            todos.isEmpty() ? STATUS_IN_PROGRESS : STATUS_PENDING));
                }
            }
        }
        return todos;
    }

    private static List<Map<String, String>> modified(final List<Map<String, String>> todos, final Map<?, ?> args,
            final String message) {
        if (!message.startsWith("Successfully")) {
            return todos;
        }
        String action = text(args.get("action"));
        switch (action) {
            case "update" -> forEachMap(args.get("todos"), change -> findById(todos, text(change.get("id")))
                    .ifPresent(todo -> overlay(todo, change)));
            case "delete" -> todos.removeIf(todo -> idsOf(args).contains(todo.get("id")));
            case "cancel" -> todos.stream().filter(todo -> idsOf(args).contains(todo.get("id")))
                    .forEach(todo -> todo.put("status", STATUS_CANCELLED));
            case "append" -> forEachMap(args.get("todos"), added -> todos.add(newItem(added)));
            case "insert_after", "insert_before" -> insert(todos, args.get("todo_data"), "insert_after".equals(action));
            default -> {
                // 未知 action（core 会以失败返回，到不了这里）：清单不变
                return todos;
            }
        }
        return todos;
    }

    private static void insert(final List<Map<String, String>> todos, final Object todoData, final boolean isAfter) {
        if (!(todoData instanceof Map<?, ?> data)) {
            return;
        }
        String targetId = text(data.get("target_id"));
        int target = -1;
        for (int i = 0; i < todos.size(); i++) {
            if (targetId.equals(todos.get(i).get("id"))) {
                target = i;
                break;
            }
        }
        if (target < 0) {
            return;
        }
        List<Map<String, String>> inserted = new ArrayList<>();
        forEachMap(data.get("items"), added -> inserted.add(newItem(added)));
        todos.addAll(isAfter ? target + 1 : target, inserted);
    }

    private static List<Map<String, String>> merged(final List<Map<String, String>> todos, final Object found) {
        forEachMap(found, seen -> {
            String id = text(seen.get("id"));
            Optional<Map<String, String>> known = findById(todos, id);
            if (known.isPresent()) {
                overlay(known.get(), seen);
                return;
            }
            if (!id.isEmpty()) {
                todos.add(newItem(seen));
            }
        });
        return todos;
    }

    private static String render(final List<Map<String, String>> todos) {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < todos.size(); i++) {
            Map<String, String> todo = todos.get(i);
            String icon = ICONS.get(todo.get("status"));
            if (icon == null) {
                continue;
            }
            String id = todo.get("id").isEmpty() ? "t" + (i + 1) : todo.get("id");
            String content = todo.get("content").replaceAll("\\s+", " ").trim();
            lines.append(icon).append(" [").append(id).append("] ").append(content)
                    .append(" (").append(todo.get("status")).append(")\n");
        }
        return lines.toString().strip();
    }

    private static void overlay(final Map<String, String> todo, final Map<?, ?> change) {
        if (change.get("content") != null) {
            todo.put("content", text(change.get("content")));
        }
        String status = text(change.get("status"));
        if (ICONS.containsKey(status) || STATUS_CANCELLED.equals(status)) {
            todo.put("status", status);
        }
    }

    private static Map<String, String> newItem(final Map<?, ?> source) {
        String status = text(source.get("status"));
        return item(text(source.get("id")), text(source.get("content")),
                ICONS.containsKey(status) || STATUS_CANCELLED.equals(status) ? status : STATUS_PENDING);
    }

    private static Map<String, String> item(final String id, final String content, final String status) {
        Map<String, String> todo = new LinkedHashMap<>();
        todo.put("id", id.trim());
        todo.put("content", content);
        todo.put("status", status);
        return todo;
    }

    private static String statusOfIcon(final String icon) {
        return switch (icon.trim()) {
            case "→", ">" -> STATUS_IN_PROGRESS;
            case "√" -> STATUS_COMPLETED;
            case "×" -> STATUS_CANCELLED;
            default -> STATUS_PENDING;
        };
    }

    private static Optional<Map<String, String>> findById(final List<Map<String, String>> todos, final String id) {
        return id.isEmpty() ? Optional.empty() : todos.stream().filter(todo -> id.equals(todo.get("id"))).findFirst();
    }

    private static List<String> idsOf(final Map<?, ?> args) {
        return args.get("ids") instanceof List<?> ids ? ids.stream().map(TodoProgressRail::text).toList() : List.of();
    }

    private static void forEachMap(final Object value, final java.util.function.Consumer<Map<?, ?>> action) {
        if (!(value instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                action.accept(map);
            }
        }
    }

    private static List<Map<String, String>> copy(final List<Map<String, String>> todos) {
        List<Map<String, String>> copied = new ArrayList<>();
        todos.forEach(todo -> copied.add(new LinkedHashMap<>(todo)));
        return copied;
    }

    private static Optional<Map<?, ?>> successData(final Object result) {
        if (result instanceof ToolOutput output) {
            return output.isSuccess() && output.getData() instanceof Map<?, ?> data ? Optional.of(data)
                    : Optional.empty();
        }
        if (result instanceof String json && json.startsWith("{")) {
            // DaToolResultJsonRail（110）先于本 rail 把 ToolOutput 写成 JSON 文本；失败写成 {"error": …}
            return DaJson.parseMap(json).filter(data -> !(data.containsKey("error") && data.size() == 1));
        }
        return result instanceof Map<?, ?> data ? Optional.of(data) : Optional.empty();
    }

    private static String text(final Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
