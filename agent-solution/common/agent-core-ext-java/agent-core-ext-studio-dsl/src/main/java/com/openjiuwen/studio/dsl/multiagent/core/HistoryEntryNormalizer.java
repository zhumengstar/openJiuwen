/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Request-history entry normalization shared by the controller history injection
 * ({@code ControllerAgent#initializeChatHistory}) and the control agent's per-agent history
 * ({@code HierarchicalControlAgent#readWorkflowChatHistory}).
 *
 * <p>Python {@code ConversationHistory.add_messages} parity ({@code context/history.py:130-175}):
 * the entry keeps the oracle {@code ConversationMessage} key set — {@code role}, {@code content},
 * {@code files}, {@code name}, {@code intent}, {@code tool_call_id}, {@code function_call},
 * {@code enable_history}, {@code agent_id} — a {@code tool_calls} list is mapped onto
 * {@code function_call} when the latter is absent, and unknown request keys are dropped.</p>
 *
 * @since 0.1.1
 */
public final class HistoryEntryNormalizer {
    private static final List<String> CONVERSATION_MESSAGE_KEYS = List.of("role", "content", "files",
            "name", "intent", "tool_call_id", "function_call", "enable_history", "agent_id");

    private HistoryEntryNormalizer() {
    }

    /**
     * Normalize a raw request history entry to the {@code ConversationMessage} key set.
     *
     * @param map raw history entry
     * @return normalized history entry
     * @since 0.1.1
     */
    public static Map<String, Object> normalizeHistoryEntry(Map<?, ?> map) {
        Map<String, Object> msg = new LinkedHashMap<>();
        for (String key : CONVERSATION_MESSAGE_KEYS) {
            if (map.containsKey(key)) {
                msg.put(key, map.get(key));
            }
        }
        if (!msg.containsKey("function_call") && map.get("tool_calls") instanceof List<?> toolCalls
                && !toolCalls.isEmpty()) {
            msg.put("function_call", toolCalls);
        }
        return msg;
    }
}
