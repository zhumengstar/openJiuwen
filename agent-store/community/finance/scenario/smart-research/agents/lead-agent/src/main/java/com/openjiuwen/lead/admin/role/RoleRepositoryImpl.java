/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.role;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link RoleRepository} 的 JdbcTemplate 实现（role 表，8 列）。
 *
 * <p>{@code findByIsSystemTrue()} 原为派生查询（方法名里 {@code True} ⇒ {@code is_system = 1}），
 * 这里以绑定参数写法 {@code is_system = ?} 传 {@code Boolean.TRUE}：H2 的列类型是 BOOLEAN、
 * MySQL 是 TINYINT(1)，绑定布尔值两边都能正确映射，写字面量 {@code 1} 反而在 H2 上不通用。
 *
 * @since v1.0.0
 */
@Repository
public class RoleRepositoryImpl extends JdbcDao<RoleEntity, String> implements RoleRepository {
    private static final Col<RoleEntity, String> ID =
            Col.of("id", String.class, RoleEntity::getId, RoleEntity::setId);

    private static final List<Col<RoleEntity, ?>> COLS = List.of(
            ID,
            Col.of("name", String.class, RoleEntity::getName, RoleEntity::setName),
            Col.of("icon", String.class, RoleEntity::getIcon, RoleEntity::setIcon),
            Col.of("description", String.class, RoleEntity::getDesc, RoleEntity::setDesc),
            Col.of("agent_ids", String.class, RoleEntity::getAgentIds, RoleEntity::setAgentIds),
            Col.of("is_system", boolean.class, RoleEntity::getIsSystem, RoleEntity::setIsSystem),
            Col.createdAt("created_at", LocalDateTime.class,
                    RoleEntity::getCreatedAt, RoleEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    RoleEntity::getUpdatedAt, RoleEntity::setUpdatedAt));

    public RoleRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "role", COLS, ID, RoleEntity::new, RoleEntity::getId, RoleEntity::setId);
    }

    @Override
    public List<RoleEntity> findByIsSystemTrue() {
        return query(selectSql() + " WHERE is_system = ?", Arrays.asList(Boolean.TRUE));
    }
}
