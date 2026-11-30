/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import com.openjiuwen.core.session.AgentSessionApi;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds stream payloads for tool script presentation events.
 *
 * @since 2026-09-08
 */
final class ToolScriptEventBuilder {
    private ToolScriptEventBuilder() {
    }

    /**
     * Builds event fields with a fallback for unavailable session identity.
     *
     * @param event event name
     * @param content configured presentation text
     * @param state attempt snapshot
     * @param session host session
     * @return event payload
     */
    static Map<String, Object> build(String event, String content, ToolScriptAttemptState state,
            AgentSessionApi session) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("event", event);
        data.put("tool", state.tool());
        data.put("content", content);
        data.put("timestamp", System.currentTimeMillis());
        String conversation = null;
        try {
            conversation = session == null ? null : session.getSessionId();
        } catch (RuntimeException error) {
            ToolScriptRail.rethrowControlInterruption(error);
            ToolScriptRail.warn(state.tool(), state.callId(), "SESSION_ID_FAILED");
        }
        data.put("conversation_id", conversation == null || conversation.isBlank() ? "unknown" : conversation);
        if (state.callId() != null && !state.callId().isBlank()) {
            data.put("tool_call_id", state.callId());
        }
        return data;
    }
}