/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
/**
 * member.
 */
import lombok.Data;

/**
 *
 * Session.
 *
 */

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * Session.
 *
 * @since 0.1.0
 */
@Entity
@Table(name = "sessions")
@Data
public class Session {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_INSTANT;

    @Id
    @Column(name = "id", length = 32)
    private String id;

    @Column(name = "customer_id", nullable = false)
    private Integer customerId;

/**
 *
 * prePersist.
 *
 */

    @Column(name = "title", nullable = false, length = 100)
    private String title = "新会话";

    @Column(name = "status", nullable = false, length = 20)
    private String status = "active";

    @Column(name = "created_at", nullable = false, updatable = false)
    private String createdAt;

    @Column(name = "updated_at", nullable = false)
    private String updatedAt;

    /**
     * prePersist.
     */
    @PrePersist
    public void prePersist() {
        String now = FMT.format(Instant.now());
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    /**
     * preUpdate.
     */
    @PreUpdate
    public void preUpdate() {
        updatedAt = FMT.format(Instant.now());
    }
}
