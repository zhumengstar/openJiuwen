/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.conversation;

import java.util.List;
import java.util.Map;

/**
 * Conversation-scoped message history SPI (Python platform parity:
 * {@code agentBuilder:conversation} Redis {@code messageList}).
 *
 * <p>Python 平台在每次请求（含中断恢复轮）按 {@code conversationId} 从 Redis 会话存储加载
 * {@code conversation_history}，执行结束后把本轮消息写回；A2A/CLI 调用方本身不携带历史。
 * Java 宿主（A2A demo、EDPA 等）通过本 SPI 提供等价存储，{@code ResumingGroupHandlerAdapter}
 * 在请求前注入 {@code conversation_history}、请求结束后保存控制器的聚合历史。</p>
 *
 * <p>实现必须容错：读写失败应返回空列表/静默降级并记录告警，不得让历史存储故障阻断对话
 * （Python {@code _load_conversation_data} 同样 soft-fail）。</p>
 *
 * @since 0.1.3
 */
public interface ConversationHistoryStore {
    /**
     * Load the persisted history of one conversation.
     *
     * @param conversationId conversation id (non-blank)
     * @return history entries shaped like {@code {role, content, agent_id?, enable_history?}},
     *         never {@code null}
     * @since 0.1.3
     */
    List<Map<String, Object>> load(String conversationId);

    /**
     * Replace the persisted history of one conversation.
     *
     * <p>Replace semantics (not append): the controller already aggregates the request history
     * with this round's messages, so the saved snapshot is authoritative — appending would
     * duplicate prior turns on every request.</p>
     *
     * @param conversationId conversation id (non-blank)
     * @param messages       full aggregated history; {@code null}/empty keeps the existing value
     * @since 0.1.3
     */
    void save(String conversationId, List<Map<String, Object>> messages);

    /**
     * Drop the persisted history of one conversation (optional).
     *
     * @param conversationId conversation id
     * @since 0.1.3
     */
    default void clear(String conversationId) {
        // optional
    }
}
