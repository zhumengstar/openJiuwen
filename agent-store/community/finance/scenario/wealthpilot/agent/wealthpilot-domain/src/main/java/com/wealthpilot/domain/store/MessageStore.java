/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wealthpilot.common.json.JsonUtils;
import com.wealthpilot.domain.entity.Message;
import com.wealthpilot.domain.repository.MessageRepository;
import com.wealthpilot.domain.repository.SessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 消息聚合存储（自 StorageService 上帝类按聚合平移；行为对齐 Python backend/app/store/db.py
 * 的 add_message/list_messages）。
 *
 * @since 0.1.0
 */
@Service
@RequiredArgsConstructor
public class MessageStore {
    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ISO_INSTANT;

    private final MessageRepository messageRepository;

    // addMessage 落消息的同时要 bump sessions.updated_at（Python db.py add_message 同款），故跨聚合持有 SessionRepository
    private final SessionRepository sessionRepository;

    // 内部 JSON 串（messages.tool_calls 落库等）统一走 JsonUtils 单例（默认命名策略，与全局 SNAKE_CASE 分工见 JsonUtils 注释）
    private final ObjectMapper objectMapper = JsonUtils.mapper();

    /**
     * addMessage.
     *
     * @param sessionId sessionId
     * @param role role
     * @param content content
     * @param reasoning reasoning
     * @param toolCalls toolCalls
     * @return result
     */

    @Transactional
    public Message addMessage(String sessionId, String role, String content, String reasoning, List<?> toolCalls) {
        Message message = new Message();
        message.setId(SessionStore.genId("msg"));
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content == null ? "" : content);
        message.setReasoning(reasoning == null ? "" : reasoning);
        try {
            message.setToolCalls(objectMapper.writeValueAsString(toolCalls == null ? List.of() : toolCalls));
        } catch (JsonProcessingException e) {
            /**
             * listMessages.
             */
            message.setToolCalls("[]");
        }
        Message saved = messageRepository.save(message);

        // 对齐 Python db.py add_message：落消息的同时 bump sessions.updated_at
        // （前端会话列表按 updated_at DESC 排序，新消息把会话顶到最前）
        String now = ISO_FMT.format(Instant.now());
        sessionRepository.findById(sessionId).ifPresent(session -> {
            session.setUpdatedAt(now);
            sessionRepository.save(session);
        });
        return saved;
    }

    /**
     * listMessages.
     *
     * @param sessionId sessionId
     * @return result
     */
    @Transactional(readOnly = true)
    public List<Message> listMessages(String sessionId) {
        return messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
    }
}
