/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tool;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link ToolRepository} 的 JdbcTemplate 实现（tool 表，7 列，主键 name）。
 *
 * @since v1.0.0
 */
@Repository
public class ToolRepositoryImpl extends JdbcDao<ToolEntity, String> implements ToolRepository {
    private static final Col<ToolEntity, String> NAME =
            Col.of("name", String.class, ToolEntity::getName, ToolEntity::setName);

    private static final List<Col<ToolEntity, ?>> COLS = List.of(
            NAME,
            Col.of("description", String.class, ToolEntity::getDescription, ToolEntity::setDescription),
            Col.of("file_path", String.class, ToolEntity::getFilePath, ToolEntity::setFilePath),
            Col.of("file_size", Long.class, ToolEntity::getFileSize, ToolEntity::setFileSize),
            Col.of("file_type", String.class, ToolEntity::getFileType, ToolEntity::setFileType),
            Col.createdAt("created_at", LocalDateTime.class,
                    ToolEntity::getCreatedAt, ToolEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    ToolEntity::getUpdatedAt, ToolEntity::setUpdatedAt));

    public ToolRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "tool", COLS, NAME, ToolEntity::new, ToolEntity::getName, ToolEntity::setName);
    }
}
