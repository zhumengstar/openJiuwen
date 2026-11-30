/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.user;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link UserRepository} 的 JdbcTemplate 实现（sys_user 表，7 列）。
 *
 * @since v1.0.0
 */
@Repository
public class UserRepositoryImpl extends JdbcDao<UserEntity, String> implements UserRepository {
    private static final Col<UserEntity, String> ID =
            Col.of("id", String.class, UserEntity::getId, UserEntity::setId);

    private static final List<Col<UserEntity, ?>> COLS = List.of(
            ID,
            Col.of("username", String.class, UserEntity::getUsername, UserEntity::setUsername),
            Col.of("role_ids", String.class, UserEntity::getRoleIds, UserEntity::setRoleIds),
            Col.of("status", String.class, UserEntity::getStatus, UserEntity::setStatus),
            Col.of("password_hash", String.class,
                    UserEntity::getPasswordHash, UserEntity::setPasswordHash),
            Col.createdAt("created_at", LocalDateTime.class,
                    UserEntity::getCreatedAt, UserEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    UserEntity::getUpdatedAt, UserEntity::setUpdatedAt));

    public UserRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "sys_user", COLS, ID, UserEntity::new, UserEntity::getId, UserEntity::setId);
    }

    @Override
    public UserEntity findByUsername(String username) {
        return queryUnique(selectSql() + " WHERE username = ?", Arrays.asList(username)).orElse(null);
    }
}
