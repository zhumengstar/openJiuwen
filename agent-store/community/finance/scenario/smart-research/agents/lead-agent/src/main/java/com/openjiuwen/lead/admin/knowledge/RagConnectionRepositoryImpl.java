/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link RagConnectionRepository} 的 JdbcTemplate 实现（rag_connection 表，9 列）。
 *
 * @since v1.0.0
 */
@Repository
public class RagConnectionRepositoryImpl extends JdbcDao<RagConnectionEntity, String>
        implements RagConnectionRepository {
    private static final Col<RagConnectionEntity, String> ID =
            Col.of("id", String.class, RagConnectionEntity::getId, RagConnectionEntity::setId);

    private static final List<Col<RagConnectionEntity, ?>> COLS = List.of(
            ID,
            Col.of("name", String.class, RagConnectionEntity::getName, RagConnectionEntity::setName),
            Col.of("provider", String.class,
                    RagConnectionEntity::getProvider, RagConnectionEntity::setProvider),
            Col.of("api_base", String.class, RagConnectionEntity::getApiBase, RagConnectionEntity::setApiBase),
            Col.of("api_key", String.class, RagConnectionEntity::getApiKey, RagConnectionEntity::setApiKey),
            Col.of("status", String.class, RagConnectionEntity::getStatus, RagConnectionEntity::setStatus),
            Col.of("description", String.class,
                    RagConnectionEntity::getDescription, RagConnectionEntity::setDescription),
            Col.createdAt("created_at", LocalDateTime.class,
                    RagConnectionEntity::getCreatedAt, RagConnectionEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    RagConnectionEntity::getUpdatedAt, RagConnectionEntity::setUpdatedAt));

    public RagConnectionRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "rag_connection", COLS, ID, RagConnectionEntity::new,
                RagConnectionEntity::getId, RagConnectionEntity::setId);
    }
}
