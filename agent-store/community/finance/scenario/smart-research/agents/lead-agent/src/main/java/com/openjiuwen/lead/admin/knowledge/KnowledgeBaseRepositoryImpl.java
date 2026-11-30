/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link KnowledgeBaseRepository} 的 JdbcTemplate 实现（knowledge_base 表，11 列）。
 *
 * @since v1.0.0
 */
@Repository
public class KnowledgeBaseRepositoryImpl extends JdbcDao<KnowledgeBaseEntity, String>
        implements KnowledgeBaseRepository {
    private static final Col<KnowledgeBaseEntity, String> ID =
            Col.of("id", String.class, KnowledgeBaseEntity::getId, KnowledgeBaseEntity::setId);

    private static final List<Col<KnowledgeBaseEntity, ?>> COLS = List.of(
            ID,
            Col.of("name", String.class, KnowledgeBaseEntity::getName, KnowledgeBaseEntity::setName),
            Col.of("store_type", String.class,
                    KnowledgeBaseEntity::getStoreType, KnowledgeBaseEntity::setStoreType),
            Col.of("doc_count", int.class,
                    KnowledgeBaseEntity::getDocCount, KnowledgeBaseEntity::setDocCount),
            Col.of("roles", String.class, KnowledgeBaseEntity::getRoles, KnowledgeBaseEntity::setRoles),
            Col.of("rag_connection_id", String.class,
                    KnowledgeBaseEntity::getRagConnectionId, KnowledgeBaseEntity::setRagConnectionId),
            Col.of("external_kb_id", String.class,
                    KnowledgeBaseEntity::getExternalKbId, KnowledgeBaseEntity::setExternalKbId),
            Col.of("status", String.class, KnowledgeBaseEntity::getStatus, KnowledgeBaseEntity::setStatus),
            Col.of("description", String.class,
                    KnowledgeBaseEntity::getDescription, KnowledgeBaseEntity::setDescription),
            Col.createdAt("created_at", LocalDateTime.class,
                    KnowledgeBaseEntity::getCreatedAt, KnowledgeBaseEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    KnowledgeBaseEntity::getUpdatedAt, KnowledgeBaseEntity::setUpdatedAt));

    public KnowledgeBaseRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "knowledge_base", COLS, ID, KnowledgeBaseEntity::new,
                KnowledgeBaseEntity::getId, KnowledgeBaseEntity::setId);
    }

    @Override
    public List<KnowledgeBaseEntity> findByStatus(String status) {
        return query(selectSql() + " WHERE status = ?", Arrays.asList(status));
    }
}
