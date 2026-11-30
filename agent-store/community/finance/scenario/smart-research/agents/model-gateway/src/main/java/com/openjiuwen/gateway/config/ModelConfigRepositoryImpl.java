/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link ModelConfigRepository} 的 JdbcTemplate 实现（替代 Spring Data JPA 动态代理）。
 *
 * <p>列映射全为显式 lambda（{@code ModelConfigEntity::getName} 之类）——交付 jar 过 ProGuard 后
 * 字段名会被改写，反射式映射会静默失效，见 {@link Col} 的类注释。
 *
 * @since v1.0.0
 */
@Repository
public class ModelConfigRepositoryImpl extends JdbcDao<ModelConfigEntity, String>
        implements ModelConfigRepository {
    private static final Col<ModelConfigEntity, String> ID =
            Col.of("id", String.class, ModelConfigEntity::getId, ModelConfigEntity::setId);

    private static final List<Col<ModelConfigEntity, ?>> COLS = List.of(
            ID,
            Col.of("name", String.class, ModelConfigEntity::getName, ModelConfigEntity::setName),
            Col.of("provider", String.class, ModelConfigEntity::getProvider, ModelConfigEntity::setProvider),
            Col.of("model", String.class, ModelConfigEntity::getModel, ModelConfigEntity::setModel),
            Col.of("api_base", String.class, ModelConfigEntity::getApiBase, ModelConfigEntity::setApiBase),
            Col.of("api_key_encrypted", String.class,
                    ModelConfigEntity::getApiKeyEncrypted, ModelConfigEntity::setApiKeyEncrypted),
            Col.of("category", String.class, ModelConfigEntity::getCategory, ModelConfigEntity::setCategory),
            Col.of("roles", String.class, ModelConfigEntity::getRoles, ModelConfigEntity::setRoles),
            Col.of("is_default", boolean.class, ModelConfigEntity::isDefault, ModelConfigEntity::setDefault),
            Col.of("status", String.class, ModelConfigEntity::getStatus, ModelConfigEntity::setStatus),
            Col.of("user_id", String.class, ModelConfigEntity::getUserId, ModelConfigEntity::setUserId),
            Col.of("user_selectable", boolean.class,
                    ModelConfigEntity::isUserSelectable, ModelConfigEntity::setUserSelectable),
            Col.of("params", String.class, ModelConfigEntity::getParams, ModelConfigEntity::setParams),
            Col.createdAt("created_at", LocalDateTime.class,
                    ModelConfigEntity::getCreatedAt, ModelConfigEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    ModelConfigEntity::getUpdatedAt, ModelConfigEntity::setUpdatedAt));

    public ModelConfigRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "model_config", COLS, ID, ModelConfigEntity::new,
                ModelConfigEntity::getId, ModelConfigEntity::setId);
    }

    @Override
    public List<ModelConfigEntity> findByStatusAndCategory(String status, String category) {
        return query(selectSql() + " WHERE status = ? AND category = ?", Arrays.asList(status, category));
    }

    @Override
    public List<ModelConfigEntity> findByStatus(String status) {
        return query(selectSql() + " WHERE status = ?", Arrays.asList(status));
    }

    @Override
    public List<ModelConfigEntity> findByStatusAndIsDefaultTrueAndCategory(String status, String category) {
        return query(selectSql() + " WHERE status = ? AND is_default = ? AND category = ?",
                Arrays.asList(status, Boolean.TRUE, category));
    }

    @Override
    public List<ModelConfigEntity> findActiveByRoleContaining(String role) {
        // 原 JPQL：m.status = 'active' AND m.roles LIKE %:role%
        return query(selectSql() + " WHERE status = ? AND roles LIKE ?", Arrays.asList("active", "%" + role + "%"));
    }

    @Override
    public List<ModelConfigEntity> findByUserId(String userId) {
        return query(selectSql() + " WHERE user_id = ?", Arrays.asList(userId));
    }

    @Override
    public List<ModelConfigEntity> findByUserSelectableTrueAndStatus(String status) {
        return query(selectSql() + " WHERE user_selectable = ? AND status = ?", Arrays.asList(Boolean.TRUE, status));
    }
}
