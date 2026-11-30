/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregated conversation history kept by the control agent (Python
 * {@code jiuwen.context.history.ConversationHistory} parity; that type does not exist in
 * {@code agent-core-java}, so this slice carries its own minimal equivalent).
 *
 * <p>History entries are {@code Map<String, Object>} shaped like the Python
 * {@code ConversationMessage} model — {@code role}, {@code content}, {@code agent_id}, ... The
 * control agent filters/replaces them per {@code agent_id} for the per-agent history isolation
 * (L2 §3.9).</p>
 *
 * @since 0.1.1
 */
public class ConversationHistory {
    private List<Map<String, Object>> msgs = new ArrayList<>();

    public ConversationHistory() {
    }

    /**
     * Python {@code ConversationHistory(initial)} parity — accepts history message maps.
     *
     * @param initial initial messages, may be null
     * @since 0.1.1
     */
    public ConversationHistory(List<Map<String, Object>> initial) {
        if (initial != null) {
            this.msgs = new ArrayList<>(initial);
        }
    }

    /**
     * Python {@code add_messages} parity — copies map-shaped messages into {@code msgs}.
     *
     * @param messages message maps (non-map entries are stringified into a {@code content} entry)
     * @since 0.1.1
     */
    public void addMessages(List<?> messages) {
        if (messages == null) {
            return;
        }
        for (Object message : messages) {
            if (message == null) {
                continue;
            }
            if (message instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> copy = (Map<String, Object>) map;
                msgs.add(new LinkedHashMap<>(copy));
            } else {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("content", String.valueOf(message));
                msgs.add(wrapped);
            }
        }
    }

    /**
     * Python {@code get_all_messages} parity.
     *
     * @return all history messages
     * @since 0.1.1
     */
    public List<Map<String, Object>> getAllMessages() {
        return new ArrayList<>(msgs);
    }

    /**
     * Python {@code msgs} attribute parity (mutable list reference).
     *
     * @return live message list
     * @since 0.1.1
     */
    public List<Map<String, Object>> getMsgs() {
        return msgs;
    }

    /**
     * Python {@code msgs} setter parity.
     *
     * @param msgs replacement message list
     * @since 0.1.1
     */
    public void setMsgs(List<Map<String, Object>> msgs) {
        this.msgs = msgs == null ? new ArrayList<>() : msgs;
    }
}
