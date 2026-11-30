/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link McpServiceEntityRepository} 的 JdbcTemplate 实现（mcp_service 表，15 列，主键 name）。
 *
 * @since v1.0.0
 */
@Repository
public class McpServiceEntityRepositoryImpl extends JdbcDao<McpServiceEntity, String>
        implements McpServiceEntityRepository {
    private static final Col<McpServiceEntity, String> NAME =
            Col.of("name", String.class, McpServiceEntity::getName, McpServiceEntity::setName);

    private static final List<Col<McpServiceEntity, ?>> COLS = List.of(
            NAME,
            Col.of("transport", String.class, McpServiceEntity::getTransport, McpServiceEntity::setTransport),
            Col.of("url", String.class, McpServiceEntity::getUrl, McpServiceEntity::setUrl),
            Col.of("command", String.class, McpServiceEntity::getCommand, McpServiceEntity::setCommand),
            Col.of("args", String.class, McpServiceEntity::getArgs, McpServiceEntity::setArgs),
            Col.of("cwd", String.class, McpServiceEntity::getCwd, McpServiceEntity::setCwd),
            Col.of("env", String.class, McpServiceEntity::getEnv, McpServiceEntity::setEnv),
            Col.of("headers", String.class, McpServiceEntity::getHeaders, McpServiceEntity::setHeaders),
            Col.of("timeout_s", Integer.class, McpServiceEntity::getTimeoutS, McpServiceEntity::setTimeoutS),
            Col.of("roles", String.class, McpServiceEntity::getRoles, McpServiceEntity::setRoles),
            Col.of("shared", boolean.class, McpServiceEntity::isShared, McpServiceEntity::setShared),
            Col.of("enabled", boolean.class, McpServiceEntity::isEnabled, McpServiceEntity::setEnabled),
            Col.of("description", String.class,
                    McpServiceEntity::getDescription, McpServiceEntity::setDescription),
            Col.createdAt("created_at", LocalDateTime.class,
                    McpServiceEntity::getCreatedAt, McpServiceEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    McpServiceEntity::getUpdatedAt, McpServiceEntity::setUpdatedAt));

    public McpServiceEntityRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "mcp_service", COLS, NAME, McpServiceEntity::new,
                McpServiceEntity::getName, McpServiceEntity::setName);
    }
}
