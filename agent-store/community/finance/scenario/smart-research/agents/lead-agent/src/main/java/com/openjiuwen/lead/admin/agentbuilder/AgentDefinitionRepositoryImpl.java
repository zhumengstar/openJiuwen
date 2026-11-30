/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * {@link AgentDefinitionRepository} 的 JdbcTemplate 实现（agent_definitions 表，10 列）。
 *
 * <p>本实体<b>没有</b> {@code @CreationTimestamp}/{@code @UpdateTimestamp}：
 * {@code createdAt}/{@code updatedAt} 是普通字段（Java 侧初值 + {@code AgentBuilderService}
 * 显式 {@code setUpdatedAt(now)}）⇒ 两列按 {@link Col.Role#NORMAL} 处理，忠实写入字段值。
 *
 * <p>{@code StartingWith} 派生查询的 LIKE 参数做了通配符转义（{@code \} / {@code %} / {@code _}），
 * 与原 Spring Data 派生查询的行为一致；不转义的话 agentId 里出现 {@code %} 会多匹配。
 *
 * @since v1.0.0
 */
@Repository
public class AgentDefinitionRepositoryImpl extends JdbcDao<AgentDefinitionEntity, String>
        implements AgentDefinitionRepository {
    private static final Col<AgentDefinitionEntity, String> ID =
            Col.of("id", String.class, AgentDefinitionEntity::getId, AgentDefinitionEntity::setId);

    private static final List<Col<AgentDefinitionEntity, ?>> COLS = List.of(
            ID,
            Col.of("agent_id", String.class,
                    AgentDefinitionEntity::getAgentId, AgentDefinitionEntity::setAgentId),
            Col.of("agent_name", String.class,
                    AgentDefinitionEntity::getAgentName, AgentDefinitionEntity::setAgentName),
            Col.of("report_type", String.class,
                    AgentDefinitionEntity::getReportType, AgentDefinitionEntity::setReportType),
            Col.of("definition_json", String.class,
                    AgentDefinitionEntity::getDefinitionJson, AgentDefinitionEntity::setDefinitionJson),
            Col.of("status", String.class,
                    AgentDefinitionEntity::getStatus, AgentDefinitionEntity::setStatus),
            Col.of("version", Integer.class,
                    AgentDefinitionEntity::getVersion, AgentDefinitionEntity::setVersion),
            Col.of("created_by", String.class,
                    AgentDefinitionEntity::getCreatedBy, AgentDefinitionEntity::setCreatedBy),
            Col.of("created_at", LocalDateTime.class,
                    AgentDefinitionEntity::getCreatedAt, AgentDefinitionEntity::setCreatedAt),
            Col.of("updated_at", LocalDateTime.class,
                    AgentDefinitionEntity::getUpdatedAt, AgentDefinitionEntity::setUpdatedAt));

    public AgentDefinitionRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "agent_definitions", COLS, ID, AgentDefinitionEntity::new,
                AgentDefinitionEntity::getId, AgentDefinitionEntity::setId);
    }

    @Override
    public Optional<AgentDefinitionEntity> findByAgentId(String agentId) {
        return queryUnique(selectSql() + " WHERE agent_id = ?", Arrays.asList(agentId));
    }

    @Override
    public List<AgentDefinitionEntity> findByStatus(String status) {
        return query(selectSql() + " WHERE status = ?", Arrays.asList(status));
    }

    @Override
    public List<AgentDefinitionEntity> findByReportType(String reportType) {
        return query(selectSql() + " WHERE report_type = ?", Arrays.asList(reportType));
    }

    @Override
    public Optional<AgentDefinitionEntity> findFirstByAgentIdAndStatusOrderByUpdatedAtDesc(
            String agentId, String status) {
        return queryOne(selectSql() + " WHERE agent_id = ? AND status = ? ORDER BY updated_at DESC LIMIT 1",
                Arrays.asList(agentId, status));
    }

    @Override
    public Optional<AgentDefinitionEntity> findFirstByAgentIdStartingWithAndStatusOrderByUpdatedAtDesc(
            String agentIdPrefix, String status) {
        return queryOne(selectSql() + " WHERE agent_id LIKE ? ESCAPE '\\' AND status = ?"
                        + " ORDER BY updated_at DESC LIMIT 1",
                Arrays.asList(startsWithPattern(agentIdPrefix).orElse(null), status));
    }

    @Override
    public Optional<AgentDefinitionEntity> findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(
            String agentIdPrefix) {
        return queryOne(selectSql() + " WHERE agent_id LIKE ? ESCAPE '\\'"
                        + " ORDER BY updated_at DESC LIMIT 1",
                Arrays.asList(startsWithPattern(agentIdPrefix).orElse(null)));
    }

    /**
     * 复现 Spring Data {@code StartingWith} 的 LIKE 转义。
     *
     * @param prefix 前缀（可空）。
     * @return 转义后的 LIKE 模式（尾部带 {@code %}）；prefix 为空时返回 {@link Optional#empty()}。
     */
    private static Optional<String> startsWithPattern(String prefix) {
        if (prefix == null) {
            return Optional.empty();
        }
        return Optional.of(prefix.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_") + "%");
    }
}
