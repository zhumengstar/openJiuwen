/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link UserKnowledgeBaseRepository} 的 JdbcTemplate 实现（user_knowledge_base 表，10 列）。
 *
 * @since v1.0.0
 */
@Repository
public class UserKnowledgeBaseRepositoryImpl extends JdbcDao<UserKnowledgeBaseEntity, String>
        implements UserKnowledgeBaseRepository {
    private static final Col<UserKnowledgeBaseEntity, String> ID =
            Col.of("id", String.class, UserKnowledgeBaseEntity::getId, UserKnowledgeBaseEntity::setId);

    private static final List<Col<UserKnowledgeBaseEntity, ?>> COLS = List.of(
            ID,
            Col.of("user_id", String.class,
                    UserKnowledgeBaseEntity::getUserId, UserKnowledgeBaseEntity::setUserId),
            Col.of("name", String.class, UserKnowledgeBaseEntity::getName, UserKnowledgeBaseEntity::setName),
            Col.of("external_kb_id", String.class,
                    UserKnowledgeBaseEntity::getExternalKbId, UserKnowledgeBaseEntity::setExternalKbId),
            Col.of("rag_connection_id", String.class,
                    UserKnowledgeBaseEntity::getRagConnectionId, UserKnowledgeBaseEntity::setRagConnectionId),
            Col.of("doc_count", int.class,
                    UserKnowledgeBaseEntity::getDocCount, UserKnowledgeBaseEntity::setDocCount),
            Col.of("status", String.class,
                    UserKnowledgeBaseEntity::getStatus, UserKnowledgeBaseEntity::setStatus),
            Col.of("description", String.class,
                    UserKnowledgeBaseEntity::getDescription, UserKnowledgeBaseEntity::setDescription),
            Col.createdAt("created_at", LocalDateTime.class,
                    UserKnowledgeBaseEntity::getCreatedAt, UserKnowledgeBaseEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    UserKnowledgeBaseEntity::getUpdatedAt, UserKnowledgeBaseEntity::setUpdatedAt));

    public UserKnowledgeBaseRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "user_knowledge_base", COLS, ID, UserKnowledgeBaseEntity::new,
                UserKnowledgeBaseEntity::getId, UserKnowledgeBaseEntity::setId);
    }

    @Override
    public List<UserKnowledgeBaseEntity> findByUserIdAndStatus(String userId, String status) {
        return query(selectSql() + " WHERE user_id = ? AND status = ?", Arrays.asList(userId, status));
    }

    @Override
    public UserKnowledgeBaseEntity findByNameAndStatus(String name, String status) {
        return queryUnique(selectSql() + " WHERE name = ? AND status = ?", Arrays.asList(name, status)).orElse(null);
    }
}
