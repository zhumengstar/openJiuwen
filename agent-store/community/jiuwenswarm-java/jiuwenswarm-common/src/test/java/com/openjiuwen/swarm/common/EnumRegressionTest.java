/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Mode;
import com.openjiuwen.swarm.common.schema.ReqMethod;

/**
 * Regression tests for {@link Mode}, {@link ReqMethod}, and {@link EventType}
 * {@code fromRaw()} methods.
 *
 * <p>Verifies acceptance criterion #4: enum {@code fromRaw} methods return
 * correct values for known inputs and appropriate defaults for unknown.
 */
@DisplayName("Enum fromRaw Regression Tests")
class EnumRegressionTest {

    // ════════════════════ Mode ════════════════════

    @Test
    @DisplayName("Mode.fromRaw: agent → AGENT")
    void mode_agent() {
        assertEquals(Mode.AGENT, Mode.fromRaw("agent"));
    }

    @Test
    @DisplayName("Mode.fromRaw: plan → AGENT (CLI alias normalizes to AGENT)")
    void mode_planAlias() {
        assertEquals(Mode.AGENT, Mode.fromRaw("plan"));
    }

    @Test
    @DisplayName("Mode.fromRaw: fast → AGENT (CLI alias normalizes to AGENT)")
    void mode_fastAlias() {
        assertEquals(Mode.AGENT, Mode.fromRaw("fast"));
    }

    @Test
    @DisplayName("Mode.fromRaw: team.plan → TEAM_PLAN_NORMAL")
    void mode_teamPlan() {
        assertEquals(Mode.TEAM_PLAN_NORMAL, Mode.fromRaw("team.plan"));
    }

    @Test
    @DisplayName("Mode.fromRaw: agent.plan → AGENT (AGENT_PLAN normalizes to AGENT)")
    void mode_agentPlan() {
        assertEquals(Mode.AGENT, Mode.fromRaw("agent.plan"));
    }

    @Test
    @DisplayName("Mode.fromRaw: agent.fast → AGENT (AGENT_FAST normalizes to AGENT)")
    void mode_agentFast() {
        assertEquals(Mode.AGENT, Mode.fromRaw("agent.fast"));
    }

    @Test
    @DisplayName("Mode.fromRaw: agent.plan with explicit AGENT_PLAN default stays AGENT")
    void mode_agentPlanDefaultOverload() {
        // The default-mode overload still normalizes AGENT_PLAN/AGENT_FAST → AGENT
        assertEquals(Mode.AGENT, Mode.fromRaw("agent.plan", Mode.AGENT_PLAN));
    }

    @Test
    @DisplayName("Mode.fromRaw: null → default AGENT")
    void mode_null() {
        assertEquals(Mode.AGENT, Mode.fromRaw(null));
    }

    @Test
    @DisplayName("Mode.fromRaw: empty string → default AGENT")
    void mode_empty() {
        assertEquals(Mode.AGENT, Mode.fromRaw(""));
    }

    @Test
    @DisplayName("Mode.fromRaw: unknown value → default AGENT")
    void mode_unknown() {
        assertEquals(Mode.AGENT, Mode.fromRaw("unknown.mode"));
    }

    @Test
    @DisplayName("Mode.fromRaw: case-insensitive AGENT → AGENT")
    void mode_caseInsensitive() {
        assertEquals(Mode.AGENT, Mode.fromRaw("AGENT"));
    }

    // ════════════════════ ReqMethod ════════════════════

    @Test
    @DisplayName("ReqMethod.fromRaw: chat.send → CHAT_SEND")
    void reqMethod_chatSend() {
        assertEquals(ReqMethod.CHAT_SEND, ReqMethod.fromRaw("chat.send"));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: chat.resume → CHAT_RESUME")
    void reqMethod_chatResume() {
        assertEquals(ReqMethod.CHAT_RESUME, ReqMethod.fromRaw("chat.resume"));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: chat.interrupt → CHAT_CANCEL")
    void reqMethod_chatInterrupt() {
        assertEquals(ReqMethod.CHAT_CANCEL, ReqMethod.fromRaw("chat.interrupt"));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: command.mcp → COMMAND_MCP")
    void reqMethod_commandMcp() {
        assertEquals(ReqMethod.COMMAND_MCP, ReqMethod.fromRaw("command.mcp"));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: initialize → INITIALIZE")
    void reqMethod_initialize() {
        assertEquals(ReqMethod.INITIALIZE, ReqMethod.fromRaw("initialize"));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: null → null")
    void reqMethod_null() {
        assertNull(ReqMethod.fromRaw(null));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: empty → null")
    void reqMethod_empty() {
        assertNull(ReqMethod.fromRaw(""));
    }

    @Test
    @DisplayName("ReqMethod.fromRaw: unknown → null")
    void reqMethod_unknown() {
        assertNull(ReqMethod.fromRaw("totally.unknown"));
    }

    // ════════════════════ EventType ════════════════════

    @Test
    @DisplayName("EventType.fromRaw: chat.delta → CHAT_DELTA")
    void eventType_chatDelta() {
        assertEquals(EventType.CHAT_DELTA, EventType.fromRaw("chat.delta"));
    }

    @Test
    @DisplayName("EventType.fromRaw: chat.final → CHAT_FINAL")
    void eventType_chatFinal() {
        assertEquals(EventType.CHAT_FINAL, EventType.fromRaw("chat.final"));
    }

    @Test
    @DisplayName("EventType.fromRaw: chat.tool_call → CHAT_TOOL_CALL")
    void eventType_toolCall() {
        assertEquals(EventType.CHAT_TOOL_CALL, EventType.fromRaw("chat.tool_call"));
    }

    @Test
    @DisplayName("EventType.fromRaw: chat.error → CHAT_ERROR")
    void eventType_chatError() {
        assertEquals(EventType.CHAT_ERROR, EventType.fromRaw("chat.error"));
    }

    @Test
    @DisplayName("EventType.fromRaw: workflow.updated → WORKFLOW_UPDATED")
    void eventType_workflowUpdated() {
        assertEquals(EventType.WORKFLOW_UPDATED, EventType.fromRaw("workflow.updated"));
    }

    @Test
    @DisplayName("EventType.fromRaw: team.task → TEAM_TASK")
    void eventType_teamTask() {
        assertEquals(EventType.TEAM_TASK, EventType.fromRaw("team.task"));
    }

    @Test
    @DisplayName("EventType.fromRaw: null → null")
    void eventType_null() {
        assertNull(EventType.fromRaw(null));
    }

    @Test
    @DisplayName("EventType.fromRaw: empty → null")
    void eventType_empty() {
        assertNull(EventType.fromRaw(""));
    }

    @Test
    @DisplayName("EventType.fromRaw: unknown → null")
    void eventType_unknown() {
        assertNull(EventType.fromRaw("nonexistent.event"));
    }
}
