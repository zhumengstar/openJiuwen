/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * {@link OutlineInstanceRepository} 的 JdbcTemplate 实现（outline_instance 表，13 列）。
 *
 * <p>本实体<b>没有</b> {@code @CreationTimestamp}/{@code @UpdateTimestamp}：
 * {@code createdAt}/{@code updatedAt} 是普通字段，由 {@code OutlineService} 显式
 * {@code setUpdatedAt(LocalDateTime.now())} ⇒ 两列都按 {@link Col.Role#NORMAL} 处理。
 * 这一点很关键：本表的 {@code findFirstBySessionIdOrderByUpdatedAtDesc} 依赖它保持新鲜。
 *
 * @since v1.0.0
 */
@Repository
public class OutlineInstanceRepositoryImpl extends JdbcDao<OutlineInstanceEntity, String>
        implements OutlineInstanceRepository {
    private static final Col<OutlineInstanceEntity, String> ID =
            Col.of("id", String.class, OutlineInstanceEntity::getId, OutlineInstanceEntity::setId);

    private static final List<Col<OutlineInstanceEntity, ?>> COLS = List.of(
            ID,
            Col.of("session_id", String.class,
                    OutlineInstanceEntity::getSessionId, OutlineInstanceEntity::setSessionId),
            Col.of("agent_id", String.class,
                    OutlineInstanceEntity::getAgentId, OutlineInstanceEntity::setAgentId),
            Col.of("l2_outline_json", String.class,
                    OutlineInstanceEntity::getL2OutlineJson, OutlineInstanceEntity::setL2OutlineJson),
            Col.of("l3_frozen_json", String.class,
                    OutlineInstanceEntity::getL3FrozenJson, OutlineInstanceEntity::setL3FrozenJson),
            Col.of("status", String.class,
                    OutlineInstanceEntity::getStatus, OutlineInstanceEntity::setStatus),
            Col.of("version", Integer.class,
                    OutlineInstanceEntity::getVersion, OutlineInstanceEntity::setVersion),
            Col.of("confirmed_at", LocalDateTime.class,
                    OutlineInstanceEntity::getConfirmedAt, OutlineInstanceEntity::setConfirmedAt),
            Col.of("confirmed_by", String.class,
                    OutlineInstanceEntity::getConfirmedBy, OutlineInstanceEntity::setConfirmedBy),
            Col.of("conflicts_json", String.class,
                    OutlineInstanceEntity::getConflictsJson, OutlineInstanceEntity::setConflictsJson),
            Col.of("research_overview_json", String.class,
                    OutlineInstanceEntity::getResearchOverviewJson,
                    OutlineInstanceEntity::setResearchOverviewJson),
            Col.of("created_at", LocalDateTime.class,
                    OutlineInstanceEntity::getCreatedAt, OutlineInstanceEntity::setCreatedAt),
            Col.of("updated_at", LocalDateTime.class,
                    OutlineInstanceEntity::getUpdatedAt, OutlineInstanceEntity::setUpdatedAt));

    public OutlineInstanceRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "outline_instance", COLS, ID, OutlineInstanceEntity::new,
                OutlineInstanceEntity::getId, OutlineInstanceEntity::setId);
    }

    @Override
    public Optional<OutlineInstanceEntity> findFirstBySessionIdOrderByUpdatedAtDesc(String sessionId) {
        return queryOne(selectSql() + " WHERE session_id = ? ORDER BY updated_at DESC LIMIT 1",
                Arrays.asList(sessionId));
    }

    @Override
    public Optional<OutlineInstanceEntity> findBySessionIdAndStatus(String sessionId, String status) {
        return queryUnique(selectSql() + " WHERE session_id = ? AND status = ?", Arrays.asList(sessionId, status));
    }
}
