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
 * {@link AgentTemplateRepository} 的 JdbcTemplate 实现（agent_templates 表，9 列）。
 *
 * <p>本实体<b>没有 {@code @CreationTimestamp}/{@code @UpdateTimestamp}</b>：
 * {@code createdAt}/{@code updatedAt} 是普通字段（Java 侧初值 + 服务层显式 set）⇒
 * 两列都按 {@link Col.Role#NORMAL} 处理，忠实写入字段值。
 *
 * @since v1.0.0
 */
@Repository
public class AgentTemplateRepositoryImpl extends JdbcDao<AgentTemplateEntity, String>
        implements AgentTemplateRepository {
    private static final Col<AgentTemplateEntity, String> ID =
            Col.of("id", String.class, AgentTemplateEntity::getId, AgentTemplateEntity::setId);

    private static final List<Col<AgentTemplateEntity, ?>> COLS = List.of(
            ID,
            Col.of("agent_id", String.class, AgentTemplateEntity::getAgentId, AgentTemplateEntity::setAgentId),
            Col.of("template_name", String.class,
                    AgentTemplateEntity::getTemplateName, AgentTemplateEntity::setTemplateName),
            Col.of("definition_json", String.class,
                    AgentTemplateEntity::getDefinitionJson, AgentTemplateEntity::setDefinitionJson),
            Col.of("source_definition_id", String.class,
                    AgentTemplateEntity::getSourceDefinitionId, AgentTemplateEntity::setSourceDefinitionId),
            Col.of("version", Integer.class, AgentTemplateEntity::getVersion, AgentTemplateEntity::setVersion),
            Col.of("created_by", String.class,
                    AgentTemplateEntity::getCreatedBy, AgentTemplateEntity::setCreatedBy),
            Col.of("created_at", LocalDateTime.class,
                    AgentTemplateEntity::getCreatedAt, AgentTemplateEntity::setCreatedAt),
            Col.of("updated_at", LocalDateTime.class,
                    AgentTemplateEntity::getUpdatedAt, AgentTemplateEntity::setUpdatedAt));

    public AgentTemplateRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "agent_templates", COLS, ID, AgentTemplateEntity::new,
                AgentTemplateEntity::getId, AgentTemplateEntity::setId);
    }

    @Override
    public Optional<AgentTemplateEntity> findByAgentId(String agentId) {
        return queryUnique(selectSql() + " WHERE agent_id = ?", Arrays.asList(agentId));
    }
}
