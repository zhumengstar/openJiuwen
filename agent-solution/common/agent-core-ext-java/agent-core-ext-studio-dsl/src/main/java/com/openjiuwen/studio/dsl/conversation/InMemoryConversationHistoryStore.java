/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.conversation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link ConversationHistoryStore} — deterministic default for unit tests and
 * single-process hosts without Redis.
 *
 * <p>History is capped at {@value #MAX_MESSAGES} entries from the tail, aligning the Python
 * platform's {@code MAX_MESSAGE_NUM} trim.</p>
 *
 * @since 0.1.3
 */
public final class InMemoryConversationHistoryStore implements ConversationHistoryStore {
    /**
     * Maximum retained messages (Python {@code MAX_MESSAGE_NUM} default).
     */
    public static final int MAX_MESSAGES = 100;

    private final Map<String, List<Map<String, Object>>> histories = new ConcurrentHashMap<>();

    @Override
    public List<Map<String, Object>> load(String conversationId) {
        List<Map<String, Object>> stored = histories.get(key(conversationId));
        return stored == null ? List.of() : copy(stored);
    }

    @Override
    public void save(String conversationId, List<Map<String, Object>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        histories.put(key(conversationId), copy(trim(messages)));
    }

    @Override
    public void clear(String conversationId) {
        histories.remove(key(conversationId));
    }

    private static String key(String conversationId) {
        return conversationId == null ? "" : conversationId;
    }

    private static List<Map<String, Object>> trim(List<Map<String, Object>> messages) {
        if (messages.size() <= MAX_MESSAGES) {
            return messages;
        }
        return messages.subList(messages.size() - MAX_MESSAGES, messages.size());
    }

    private static List<Map<String, Object>> copy(List<Map<String, Object>> messages) {
        List<Map<String, Object>> out = new ArrayList<>(messages.size());
        for (Map<String, Object> message : messages) {
            out.add(message == null ? null : new LinkedHashMap<>(message));
        }
        return out;
    }
}
