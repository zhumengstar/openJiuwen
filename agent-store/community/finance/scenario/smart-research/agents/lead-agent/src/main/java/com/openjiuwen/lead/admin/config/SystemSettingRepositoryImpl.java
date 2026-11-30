/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.config;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link SystemSettingRepository} 的 JdbcTemplate 实现（system_setting 表，4 列）。
 *
 * @since v1.0.0
 */
@Repository
public class SystemSettingRepositoryImpl extends JdbcDao<SystemSettingEntity, String>
        implements SystemSettingRepository {
    private static final Col<SystemSettingEntity, String> ID =
            Col.of("id", String.class, SystemSettingEntity::getId, SystemSettingEntity::setId);

    private static final List<Col<SystemSettingEntity, ?>> COLS = List.of(
            ID,
            Col.of("value", String.class, SystemSettingEntity::getValue, SystemSettingEntity::setValue),
            Col.createdAt("created_at", LocalDateTime.class,
                    SystemSettingEntity::getCreatedAt, SystemSettingEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    SystemSettingEntity::getUpdatedAt, SystemSettingEntity::setUpdatedAt));

    public SystemSettingRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "system_setting", COLS, ID, SystemSettingEntity::new,
                SystemSettingEntity::getId, SystemSettingEntity::setId);
    }
}
