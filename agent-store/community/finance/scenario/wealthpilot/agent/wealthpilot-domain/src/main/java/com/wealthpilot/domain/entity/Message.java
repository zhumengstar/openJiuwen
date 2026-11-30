/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
/**
 * member.
 */
import lombok.Data;

/**
 *
 * Message.
 *
 */

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * Message.
 *
 * @since 0.1.0
 */
@Entity
@Table(name = "messages")
@Data
public class Message {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_INSTANT;

    @Id
    @Column(name = "id", length = 32)
    private String id;

    @Column(name = "session_id", nullable = false, length = 32)
    private String sessionId;

    @Column(name = "role", nullable = false, length = 20)
    private String role;

    @Lob
    @Column(name = "content", nullable = false)
    private String content = "";

/**
 *
 * prePersist.
 *
 */

    @Lob
    @Column(name = "reasoning", nullable = false)
    private String reasoning = "";

    @Lob
    @Column(name = "tool_calls", nullable = false)
    private String toolCalls = "[]";

    @Column(name = "created_at", nullable = false, updatable = false)
    private String createdAt;

    /**
     * prePersist.
     */
    @PrePersist
    public void prePersist() {
        String now = FMT.format(Instant.now());
        if (createdAt == null) {
            createdAt = now;
        }
    }
}
