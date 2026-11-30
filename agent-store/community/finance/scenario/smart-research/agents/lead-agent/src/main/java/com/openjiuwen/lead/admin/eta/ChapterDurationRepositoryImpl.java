/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link ChapterDurationRepository} 的 JdbcTemplate 实现（chapter_duration 表，5 列）。
 *
 * <p>主键 {@code id} 是 {@code BIGINT AUTO_INCREMENT}（原 {@code @GeneratedValue(IDENTITY)}）⇒
 * 构造器最后一个参数传 {@code true}：INSERT 不写 id 列并回填实体。
 *
 * @since v1.0.0
 */
@Repository
public class ChapterDurationRepositoryImpl extends JdbcDao<ChapterDurationEntity, Long>
        implements ChapterDurationRepository {
    private static final Col<ChapterDurationEntity, Long> ID =
            Col.of("id", Long.class, ChapterDurationEntity::getId, ChapterDurationEntity::setId);

    private static final List<Col<ChapterDurationEntity, ?>> COLS = List.of(
            ID,
            Col.of("agent_id", String.class,
                    ChapterDurationEntity::getAgentId, ChapterDurationEntity::setAgentId),
            Col.of("skill", String.class, ChapterDurationEntity::getSkill, ChapterDurationEntity::setSkill),
            Col.of("chapter_num", int.class,
                    ChapterDurationEntity::getChapterNum, ChapterDurationEntity::setChapterNum),
            Col.of("duration_ms", long.class,
                    ChapterDurationEntity::getDurationMs, ChapterDurationEntity::setDurationMs),
            Col.createdAt("created_at", LocalDateTime.class,
                    ChapterDurationEntity::getCreatedAt, ChapterDurationEntity::setCreatedAt));

    public ChapterDurationRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "chapter_duration", COLS, ID, ChapterDurationEntity::new,
                ChapterDurationEntity::getId, ChapterDurationEntity::setId, true);
    }

    @Override
    public List<Long> findRecentDurationsBySkill(String skill, int limit) {
        // 原 JPQL：WHERE (:skill IS NOT NULL AND d.skill = :skill) —— skill 为 null 时
        // "NULL IS NOT NULL" 恒为 false ⇒ 结果为空。等价地在 Java 侧短路，语义相同且更直观。
        if (skill == null) {
            return List.of();
        }
        return jdbc().queryForList(
                "SELECT duration_ms FROM chapter_duration WHERE skill = ?"
                        + " ORDER BY created_at DESC LIMIT ?",
                Long.class, skill, limit);
    }

    @Override
    public List<Long> findRecentDurationsByAgent(String agentId, int limit) {
        return jdbc().queryForList(
                "SELECT duration_ms FROM chapter_duration WHERE agent_id = ?"
                        + " ORDER BY created_at DESC LIMIT ?",
                Long.class, agentId, limit);
    }
}
