/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Data;
/**
 * member.
 */
import lombok.ToString;

/**
 *
 * McpServer.
 *
 */

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * McpServer.
 *
 * @since 0.1.0
 */
@Entity
@Table(name = "mcp_servers")
@Data
public class McpServer {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_INSTANT;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Integer id;

    @Column(name = "name", nullable = false, unique = true, length = 100)
    private String name;

    @Column(name = "url", nullable = false, length = 500)
    private String url;

    @Column(name = "enabled", nullable = false)
    private Boolean enabled = true;

/**
 *
 * prePersist.
 *
 */

    /**
     * 明文 token 严禁出现在 toString（日志/异常拼接等潜伏出口）——API 出口一律经 TokenMasker 打码
     */
    @ToString.Exclude
    @Column(name = "api_token", nullable = false, length = 500)
    private String apiToken = "";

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
