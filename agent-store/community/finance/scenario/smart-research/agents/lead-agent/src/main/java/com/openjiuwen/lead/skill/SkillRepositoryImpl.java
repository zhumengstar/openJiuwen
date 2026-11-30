/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link SkillRepository} 的 JdbcTemplate 实现（skill 表，9 列，主键 name）。
 *
 * @since v1.0.0
 */
@Repository
public class SkillRepositoryImpl extends JdbcDao<SkillEntity, String> implements SkillRepository {
    private static final Col<SkillEntity, String> NAME =
            Col.of("name", String.class, SkillEntity::getName, SkillEntity::setName);

    private static final List<Col<SkillEntity, ?>> COLS = List.of(
            NAME,
            Col.of("description", String.class, SkillEntity::getDescription, SkillEntity::setDescription),
            Col.of("skill_name_cn", String.class, SkillEntity::getSkillNameCn, SkillEntity::setSkillNameCn),
            Col.of("agent_ids", String.class, SkillEntity::getAgentIds, SkillEntity::setAgentIds),
            Col.of("file_path", String.class, SkillEntity::getFilePath, SkillEntity::setFilePath),
            Col.of("file_size", Long.class, SkillEntity::getFileSize, SkillEntity::setFileSize),
            Col.of("status", String.class, SkillEntity::getStatus, SkillEntity::setStatus),
            Col.createdAt("created_at", LocalDateTime.class,
                    SkillEntity::getCreatedAt, SkillEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    SkillEntity::getUpdatedAt, SkillEntity::setUpdatedAt));

    public SkillRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "skill", COLS, NAME, SkillEntity::new,
                SkillEntity::getName, SkillEntity::setName);
    }
}
