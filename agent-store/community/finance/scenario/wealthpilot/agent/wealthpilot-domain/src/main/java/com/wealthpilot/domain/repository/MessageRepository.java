/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.Message;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * MessageRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface MessageRepository extends JpaRepository<Message, String> {
    /**
     * findBySessionIdOrderByCreatedAtAsc.
     *
     * @param sessionId sessionId
     * @return result
     */
    List<Message> findBySessionIdOrderByCreatedAtAsc(String sessionId);

    /**
     * deleteBySessionId.
     *
     * @param sessionId sessionId
     */
    void deleteBySessionId(String sessionId);
}
