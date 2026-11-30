/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.Session;
import com.wealthpilot.domain.repository.MessageRepository;
import com.wealthpilot.domain.repository.SessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 会话聚合存储（自 StorageService 上帝类按聚合平移；行为对齐 Python backend/app/store/db.py
 * 的 create_session/get_session/list_sessions/update_session/delete_session）。
 *
 * @since 0.1.0
 */
@Service
@RequiredArgsConstructor
public class SessionStore {
    private final SessionRepository sessionRepository;
    private final MessageRepository messageRepository;

    static String genId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /**
     * createSession.
     *
     * @param customerId customerId
     * @param title title
     * @return result
     */

    @Transactional
    public Session createSession(Integer customerId, String title) {
        Session session = new Session();
        session.setId(genId("sess"));
        session.setCustomerId(customerId);
        session.setTitle(title == null || title.isBlank() ? "新会话" : title);
        session.setStatus("active");
        return sessionRepository.save(session);
    }

/**
 *
 * updateSession.
 *
 * @param sessionId sessionId
 * @return result
 */

    @Transactional(readOnly = true)
    public Session getSession(String sessionId) {
        return sessionRepository.findById(sessionId).orElse(null);
    }

    /**
     * listSessions.
     *
     * @param customerId customerId
     * @param includeArchived includeArchived
     * @return result
     */

    @Transactional(readOnly = true)
    public List<Session> listSessions(Integer customerId, boolean includeArchived) {
        if (includeArchived) {
            return sessionRepository.findByCustomerIdOrderByUpdatedAtDesc(customerId);
        }
        return sessionRepository.findByCustomerIdAndStatusOrderByUpdatedAtDesc(customerId, "active");
    }

    /**
     * updateSession.
     *
     * @param sessionId sessionId
     * @param title title
     * @param status status
     * @return result
     */
    @Transactional
    public Optional<Session> updateSession(String sessionId, String title, String status) {
        return sessionRepository.findById(sessionId).map(session -> {
            if (title != null) {
                session.setTitle(title);
            }
            if (status != null) {
                session.setStatus(status);
            }
            return sessionRepository.save(session);
        });
    }

    /**
     * 删除会话并级联删消息（Python db.py delete_session：先 DELETE messages 再 DELETE sessions）
     *
     * @param sessionId sessionId
     * @return result
     */
    @Transactional
    public boolean deleteSession(String sessionId) {
        if (!sessionRepository.existsById(sessionId)) {
            return false;
        }
        messageRepository.deleteBySessionId(sessionId);
        sessionRepository.deleteById(sessionId);
        return true;
    }
}
