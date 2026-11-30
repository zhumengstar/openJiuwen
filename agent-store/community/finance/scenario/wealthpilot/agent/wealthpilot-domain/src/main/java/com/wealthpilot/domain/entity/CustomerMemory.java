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
 * CustomerMemory.
 *
 */

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * CustomerMemory.
 *
 * @since 0.1.0
 */
@Entity
@Table(name = "customer_memory")
@Data
public class CustomerMemory {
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

    @Column(name = "kind", nullable = false, length = 20)
    private String kind = "insight";

    @Lob
    @Column(name = "content", nullable = false)
    private String content;

    @Column(name = "created_at", nullable = false, updatable = false)
    private String createdAt;

    /**
     * prePersist.
     */
    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = FMT.format(Instant.now());
        }
    }
}
