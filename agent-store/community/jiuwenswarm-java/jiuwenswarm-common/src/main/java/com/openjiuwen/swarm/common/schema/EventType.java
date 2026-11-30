/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import java.util.HashMap;
import java.util.Map;

/**
 * Wire event-name enumeration.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.message.EventType} enum.
 *
 * @since 0.2.0
 */
public enum EventType {
    CONNECTION_ACK("connection.ack"),
    HELLO("hello"),
    CHAT_DELTA("chat.delta"),
    CHAT_REASONING("chat.reasoning"),
    CHAT_USAGE_METADATA("chat.usage_metadata"),
    CHAT_USAGE_SUMMARY("chat.usage_summary"),
    CHAT_FINAL("chat.final"),
    CHAT_RETRACT("chat.retract"),
    CHAT_MEDIA("chat.media"),
    CHAT_FILE("chat.file"),
    CHAT_TOOL_CALL("chat.tool_call"),
    CHAT_TOOL_UPDATE("chat.tool_update"),
    CHAT_TOOL_RESULT("chat.tool_result"),
    CHAT_SYMPHONY_STATUS("chat.symphony_status"),
    CONTEXT_USAGE("context.usage"),
    TODO_UPDATED("todo.updated"),
    CHAT_PROCESSING_STATUS("chat.processing_status"),
    CHAT_ERROR("chat.error"),
    CHAT_INTERRUPT_RESULT("chat.interrupt_result"),
    CHAT_EVOLUTION_STATUS("chat.evolution_status"),
    CHAT_SUBTASK_UPDATE("chat.subtask_update"),
    CHAT_ASK_USER_QUESTION("chat.ask_user_question"),
    PLAN_APPROVAL_REQUIRED("plan.approval_required"),
    CHAT_SESSION_RESULT("chat.session_result"),
    GOAL_SNAPSHOT("goal.snapshot"),
    GOAL_UPDATED("goal.updated"),
    RUNTIME_ACCEPTED("runtime.accepted"),
    EXECUTION_ERROR("execution.error"),
    TEAM_MEMBER("team.member"),
    TEAM_TASK("team.task"),
    TEAM_MESSAGE("team.message"),
    WORKFLOW_UPDATED("workflow.updated"),
    HEARTBEAT_RELAY("heartbeat.relay"),
    HISTORY_GET("history.message"),
    PROACTIVE_RECOMMENDATION("proactive_recommendation");

    private final String value;

    EventType(String value) {
        this.value = value;
    }

    /**
     * Wire string value (e.g. {@code "chat.delta"}).
     *
     * @return the wire event name
     * @since 0.2.0
     */
    public String value() {
        return value;
    }

    private static final Map<String, EventType> VALUE_INDEX = new HashMap<>();
    static {
        for (EventType e : values()) {
            VALUE_INDEX.put(e.value, e);
        }
    }

    /**
     * Resolve a raw wire event string to an {@link EventType}.
     *
     * @param raw raw wire string
     * @return the matching constant, or {@code null} if not found
     * @since 0.2.0
     */
    public static EventType fromRaw(String raw) {
        if (raw == null) {
            return null;
        }
        return VALUE_INDEX.get(raw);
    }
}
