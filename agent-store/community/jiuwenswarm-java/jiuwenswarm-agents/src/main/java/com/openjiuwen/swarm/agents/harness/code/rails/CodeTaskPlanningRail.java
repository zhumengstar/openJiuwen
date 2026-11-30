/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.schema.task.TodoItem;
import com.openjiuwen.harness.schema.task.TodoStatus;
import com.openjiuwen.swarm.agents.harness.code.tools.CodeTodoTools;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Code-mode TaskPlanningRail with CC-aligned todo tools and reminders.
 *
 * <p>Translation of {@code CodeTaskPlanningRail} from
 * {@code jiuwenswarm/agents/harness/code/rails/code_task_planning_rail.py}.
 *
 * <p>The Python version overrides tool registration to use {@code CodeTodo*} tool
 * classes with shorter, CC-aligned descriptions. In Java, we override
 * {@link #buildToolCards(String, String)} to produce {@link CodeTodoTools} cards
 * instead of the parent's standard cards.
 *
 * <p>The task-reminder attachment system (prompting the model to use todo tools
 * after a period of inactivity) is also translated, though the Java
 * {@code PromptAttachmentManager} is not yet available (risk 9), so reminders
 * are logged but not injected into the prompt.
 */
public class CodeTaskPlanningRail extends TaskPlanningRail {

    private static final Logger LOGGER = Logger.getLogger(CodeTaskPlanningRail.class.getName());

    private static final int TASK_REMINDER_TURNS_SINCE_MANAGEMENT = 10;
    private static final int TASK_REMINDER_TURNS_BETWEEN_REMINDERS = 10;
    private static final int MAX_TRACKED_TASK_REMINDER_SESSIONS = 1000;

    private final int taskReminderTurnsSinceManagement;
    private final int taskReminderTurnsBetweenReminders;
    private final int maxTrackedTaskReminderSessions;

    private final Map<String, Integer> turnsSinceTaskManagement = new HashMap<>();
    private final Map<String, Integer> turnsSinceTaskReminder = new HashMap<>();
    private final List<String> trackedTaskReminderSessions = new ArrayList<>();

    /**
     * Create a code-mode task planning rail with default reminder thresholds.
     */
    public CodeTaskPlanningRail() {
        this(TASK_REMINDER_TURNS_SINCE_MANAGEMENT, TASK_REMINDER_TURNS_BETWEEN_REMINDERS,
                MAX_TRACKED_TASK_REMINDER_SESSIONS);
    }

    /**
     * Create a code-mode task planning rail with custom reminder thresholds.
     *
     * @param taskReminderTurnsSinceManagement  turns without todo management before first reminder
     * @param taskReminderTurnsBetweenReminders  minimum turns between consecutive reminders
     * @param maxTrackedTaskReminderSessions     max sessions to track for reminders
     */
    public CodeTaskPlanningRail(int taskReminderTurnsSinceManagement, int taskReminderTurnsBetweenReminders,
            int maxTrackedTaskReminderSessions) {
        super();
        this.taskReminderTurnsSinceManagement = taskReminderTurnsSinceManagement;
        this.taskReminderTurnsBetweenReminders = taskReminderTurnsBetweenReminders;
        this.maxTrackedTaskReminderSessions = Math.max(1, maxTrackedTaskReminderSessions);
    }

    /**
     * Build CC-aligned todo tool cards instead of the parent's standard cards.
     *
     * <p>This override is called by the parent {@link TaskPlanningRail#init} when
     * it needs tool cards. Since the Java parent doesn't have this hook, the
     * cards are produced here for external registration.
     *
     * @param agentId agent id for tool-id suffixing
     * @param language language code
     * @return list of code-mode todo tool cards
     */
    public List<com.openjiuwen.core.foundation.tool.ToolCard> buildToolCards(String agentId, String language) {
        return CodeTodoTools.buildAllCodeTodoCards(agentId);
    }

    /**
     * Refresh the per-call task_reminder attachment.
     *
     * <p>Code mode intentionally avoids the parent rail's static todo prompt
     * section. It still preserves the parent's model-selection behavior: when
     * the model has gone many turns without using todo tools, add one runtime
     * prompt attachment that reminds it of the task tools and includes current
     * todos.
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        // Delegate to parent for model selection and todo prompt injection
        super.beforeModelCall(ctx);

        String sessionId = sessionId(ctx);
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }

        trackTaskReminderSession(sessionId);
        int turnsSinceManagement = turnsSinceTaskManagement.getOrDefault(sessionId, 0) + 1;
        int turnsSinceReminder = turnsSinceTaskReminder.getOrDefault(sessionId, 0) + 1;
        turnsSinceTaskManagement.put(sessionId, turnsSinceManagement);
        turnsSinceTaskReminder.put(sessionId, turnsSinceReminder);

        boolean shouldRemind = turnsSinceManagement >= taskReminderTurnsSinceManagement
                && turnsSinceReminder >= taskReminderTurnsBetweenReminders;
        if (!shouldRemind) {
            return;
        }

        List<TodoItem> todos = loadFreshTodosSafe(sessionId);
        String content = buildTaskReminderContent(todos);

        // Risk 9: PromptAttachmentManager not available in Java yet.
        // Log the reminder so it's visible; full injection deferred until the
        // prompt-attachment system is translated from openjiuwen.
        LOGGER.fine("[CodeTaskPlanningRail] task reminder for session " + sessionId
                + " (" + todos.size() + " todos): " + content.substring(0, Math.min(80, content.length())));
        turnsSinceTaskReminder.put(sessionId, 0);
    }

    /**
     * Reset the task-management counter when a todo tool is called.
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        super.afterToolCall(ctx);

        if (!isTodoToolCall(ctx)) {
            return;
        }

        String sessionId = sessionId(ctx);
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        turnsSinceTaskManagement.put(sessionId, 0);
    }

    /**
     * Clear per-session reminder state when the invoke completes.
     */
    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        String sessionId = sessionId(ctx);
        try {
            super.afterInvoke(ctx);
        } finally {
            if (sessionId != null && !sessionId.isBlank()) {
                clearTaskReminderSessionState(sessionId);
            }
        }
    }

    /**
     * Extract the session id from the callback context.
     */
    private static String sessionId(AgentCallbackContext ctx) {
        if (ctx == null || ctx.getSession() == null) {
            return null;
        }
        AgentSessionApi session = ctx.getSession();
        return session.getSessionId();
    }

    /**
     * Check whether the current tool call is a todo tool call.
     */
    private static boolean isTodoToolCall(AgentCallbackContext ctx) {
        if (ctx == null || !(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return false;
        }
        String toolName = inputs.getToolName();
        return toolName != null && toolName.startsWith("todo_");
    }

    /**
     * Track a session for task-reminder purposes, evicting the oldest when over capacity.
     */
    private void trackTaskReminderSession(String sessionId) {
        trackedTaskReminderSessions.remove(sessionId);
        trackedTaskReminderSessions.add(sessionId);
        while (trackedTaskReminderSessions.size() > maxTrackedTaskReminderSessions) {
            String evicted = trackedTaskReminderSessions.remove(0);
            clearTaskReminderSessionState(evicted);
        }
    }

    /**
     * Clear per-session task-reminder tracking state.
     */
    private void clearTaskReminderSessionState(String sessionId) {
        turnsSinceTaskManagement.remove(sessionId);
        turnsSinceTaskReminder.remove(sessionId);
        trackedTaskReminderSessions.remove(sessionId);
    }

    /**
     * Load fresh todos from the todo tool, swallowing errors.
     */
    private List<TodoItem> loadFreshTodosSafe(String sessionId) {
        try {
            return getTodosCache().getOrDefault(sessionId, List.of());
        } catch (RuntimeException ignored) {
            LOGGER.fine("[CodeTaskPlanningRail] failed to load fresh todos for session " + sessionId);
            return List.of();
        }
    }

    /**
     * Build the task-reminder content string.
     *
     * @param todos current todo items
     * @return reminder text including the standard message and any existing tasks
     */
    public static String buildTaskReminderContent(List<TodoItem> todos) {
        String message = "The task tools haven't been used recently. If you're working on "
                + "tasks that would benefit from tracking progress, consider using "
                + "todo_create to add new tasks and todo_modify to update task status "
                + "(set to in_progress when starting, completed when done). Also "
                + "consider cleaning up the task list if it has become stale. Only "
                + "use these if relevant to the current work. This is just a gentle "
                + "reminder - ignore if not applicable. Make sure that you NEVER "
                + "mention this reminder to the user";
        if (todos == null || todos.isEmpty()) {
            return message;
        }
        StringBuilder taskItems = new StringBuilder();
        for (TodoItem todo : todos) {
            if (todo == null) {
                continue;
            }
            String status = todo.getStatus() != null ? todo.getStatus().name() : "UNKNOWN";
            taskItems.append("#").append(todo.getId()).append(". [").append(status).append("] ")
                    .append(todo.getContent() != null ? todo.getContent() : "").append("\n");
        }
        return message + "\n\nHere are the existing tasks:\n\n" + taskItems.toString().strip();
    }
}
