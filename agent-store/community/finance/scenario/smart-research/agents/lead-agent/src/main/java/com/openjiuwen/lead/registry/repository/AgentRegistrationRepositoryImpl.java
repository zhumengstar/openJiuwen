/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.registry.repository;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import com.openjiuwen.lead.registry.entity.AgentPk;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link AgentRegistrationRepository} 的 JdbcTemplate 实现（agents 表，21 列）。
 *
 * <p><b>⚠️ 表名撞车提醒</b>：本表就叫 {@code agents}（子智能体注册表，联合主键 agent_id+endpoint），
 * <b>不是</b> {@code agent_definitions}（智能体定义表）。
 *
 * <p>联合主键 ⇒ 覆写 {@link #keyArgsOf} / {@link #keyArgsFromId} 把 {@link AgentPk} 拆成两列值。
 *
 * @since v1.0.0
 */
@Repository
public class AgentRegistrationRepositoryImpl extends JdbcDao<AgentRegistrationEntity, AgentPk>
        implements AgentRegistrationRepository {
    private static final Col<AgentRegistrationEntity, String> AGENT_ID =
            Col.of("agent_id", String.class,
                    AgentRegistrationEntity::getAgentId, AgentRegistrationEntity::setAgentId);

    private static final Col<AgentRegistrationEntity, String> ENDPOINT =
            Col.of("endpoint", String.class,
                    AgentRegistrationEntity::getEndpoint, AgentRegistrationEntity::setEndpoint);

    private static final List<Col<AgentRegistrationEntity, ?>> COLS = List.of(
            AGENT_ID,
            Col.of("display_name", String.class,
                    AgentRegistrationEntity::getDisplayName, AgentRegistrationEntity::setDisplayName),
            Col.of("role", String.class, AgentRegistrationEntity::getRole, AgentRegistrationEntity::setRole),
            Col.of("version", String.class,
                    AgentRegistrationEntity::getVersion, AgentRegistrationEntity::setVersion),
            ENDPOINT,
            Col.of("status", String.class,
                    AgentRegistrationEntity::getStatus, AgentRegistrationEntity::setStatus),
            Col.of("traffic_weight", int.class,
                    AgentRegistrationEntity::getTrafficWeight, AgentRegistrationEntity::setTrafficWeight),
            Col.of("canary_tag", String.class,
                    AgentRegistrationEntity::getCanaryTag, AgentRegistrationEntity::setCanaryTag),
            Col.of("load_ratio", double.class,
                    AgentRegistrationEntity::getLoadRatio, AgentRegistrationEntity::setLoadRatio),
            Col.of("avg_latency_ms", long.class,
                    AgentRegistrationEntity::getAvgLatencyMs, AgentRegistrationEntity::setAvgLatencyMs),
            Col.of("total_calls", long.class,
                    AgentRegistrationEntity::getTotalCalls, AgentRegistrationEntity::setTotalCalls),
            Col.of("success_calls", long.class,
                    AgentRegistrationEntity::getSuccessCalls, AgentRegistrationEntity::setSuccessCalls),
            Col.of("tenant_id", String.class,
                    AgentRegistrationEntity::getTenantId, AgentRegistrationEntity::setTenantId),
            Col.of("intents", String.class,
                    AgentRegistrationEntity::getIntents, AgentRegistrationEntity::setIntents),
            Col.of("tags", String.class, AgentRegistrationEntity::getTags, AgentRegistrationEntity::setTags),
            Col.of("capabilities", String.class,
                    AgentRegistrationEntity::getCapabilities, AgentRegistrationEntity::setCapabilities),
            Col.of("data_sources", String.class,
                    AgentRegistrationEntity::getDataSources, AgentRegistrationEntity::setDataSources),
            Col.of("description", String.class,
                    AgentRegistrationEntity::getDescription, AgentRegistrationEntity::setDescription),
            Col.of("agent_secret", String.class,
                    AgentRegistrationEntity::getAgentSecret, AgentRegistrationEntity::setAgentSecret),
            Col.createdAt("created_at", LocalDateTime.class,
                    AgentRegistrationEntity::getCreatedAt, AgentRegistrationEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    AgentRegistrationEntity::getUpdatedAt, AgentRegistrationEntity::setUpdatedAt));

    public AgentRegistrationRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "agents", COLS,
                List.<Col<AgentRegistrationEntity, ?>>of(AGENT_ID, ENDPOINT),
                AgentRegistrationEntity::new,
                e -> new AgentPk(e.getAgentId(), e.getEndpoint()),
                (e, pk) -> {
                    // 联合主键非自增，不会走到回填路径
                },
                false);
    }

    @Override
    protected List<Object> keyArgsOf(AgentRegistrationEntity entity) {
        return Arrays.asList(entity.getAgentId(), entity.getEndpoint());
    }

    @Override
    protected List<Object> keyArgsFromId(AgentPk id) {
        return Arrays.asList(id.getAgentId(), id.getEndpoint());
    }

    @Override
    public List<AgentRegistrationEntity> findByStatus(String status) {
        return query(selectSql() + " WHERE status = ?", Arrays.asList(status));
    }

    @Override
    public List<AgentRegistrationEntity> findByAgentId(String agentId) {
        return query(selectSql() + " WHERE agent_id = ?", Arrays.asList(agentId));
    }

    @Override
    public void deleteByAgentId(String agentId) {
        // 原派生 delete：删同 agent_id 的全部副本（多行）
        jdbc().update("DELETE FROM agents WHERE agent_id = ?", agentId);
    }
}
