/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link ConversationRepository} 的 JdbcTemplate 实现（conversation 表，16 列）。
 *
 * <p>原 JPQL 里的 {@code COUNT(c)} 一律转 {@code COUNT(*)}（本表无外连接，两者等价）。
 * 投影接口 {@code AgentCallAgg} 用显式 record 填充，按别名取值。
 *
 * @since v1.0.0
 */
@Repository
public class ConversationRepositoryImpl extends JdbcDao<ConversationEntity, String>
        implements ConversationRepository {
    private static final String TABLE = "conversation";

    /** 报告会话的公共过滤条件（deleted=false 且 agentType 非空，空/NULL 为闲聊）。 */
    private static final String REPORT_FILTER =
            "deleted = ? AND agent_type IS NOT NULL AND agent_type <> ''";

    /** 按 agentType 分组的公共 SELECT。 */
    private static final String GROUP_BY_AGENT =
            "SELECT agent_type AS agent_type, COUNT(*) AS cnt FROM " + TABLE;

    private static final Col<ConversationEntity, String> ID =
            Col.of("id", String.class, ConversationEntity::getId, ConversationEntity::setId);

    private static final List<Col<ConversationEntity, ?>> COLS = List.of(
            ID,
            Col.of("user_id", String.class, ConversationEntity::getUserId, ConversationEntity::setUserId),
            Col.of("role", String.class, ConversationEntity::getRole, ConversationEntity::setRole),
            Col.of("agent_type", String.class,
                    ConversationEntity::getAgentType, ConversationEntity::setAgentType),
            Col.of("agent_name", String.class,
                    ConversationEntity::getAgentName, ConversationEntity::setAgentName),
            Col.of("model_config_id", String.class,
                    ConversationEntity::getModelConfigId, ConversationEntity::setModelConfigId),
            Col.of("params", String.class, ConversationEntity::getParams, ConversationEntity::setParams),
            Col.of("selected_kb", String.class,
                    ConversationEntity::getSelectedKb, ConversationEntity::setSelectedKb),
            Col.of("ticket_no", String.class,
                    ConversationEntity::getTicketNo, ConversationEntity::setTicketNo),
            Col.of("title", String.class, ConversationEntity::getTitle, ConversationEntity::setTitle),
            Col.of("report_subject", String.class,
                    ConversationEntity::getReportSubject, ConversationEntity::setReportSubject),
            Col.of("pinned", boolean.class,
                    ConversationEntity::getPinned, ConversationEntity::setPinned),
            Col.of("deleted", boolean.class,
                    ConversationEntity::getDeleted, ConversationEntity::setDeleted),
            Col.of("messages", String.class,
                    ConversationEntity::getMessages, ConversationEntity::setMessages),
            Col.createdAt("created_at", LocalDateTime.class,
                    ConversationEntity::getCreatedAt, ConversationEntity::setCreatedAt),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    ConversationEntity::getUpdatedAt, ConversationEntity::setUpdatedAt));

    private static final RowMapper<AgentCallAgg> AGENT_CALL_AGG = (rs, i) -> new AgentCallAggImpl(
            rs.getString("agent_type"), Long.valueOf(rs.getLong("cnt")));

    public ConversationRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, TABLE, COLS, ID, ConversationEntity::new,
                ConversationEntity::getId, ConversationEntity::setId);
    }

    @Override
    public List<ConversationEntity> findByUserIdAndDeletedFalseOrderByCreatedAtDesc(String userId) {
        return query(selectSql() + " WHERE user_id = ? AND deleted = ? ORDER BY created_at DESC",
                Arrays.asList(userId, Boolean.FALSE));
    }

    @Override
    public List<ConversationEntity> findByUserIdAndDeletedFalseOrderByUpdatedAtDesc(String userId) {
        return query(selectSql() + " WHERE user_id = ? AND deleted = ? ORDER BY updated_at DESC",
                Arrays.asList(userId, Boolean.FALSE));
    }

    @Override
    public List<ConversationEntity> findByDeletedFalseOrderByCreatedAtDesc() {
        return query(selectSql() + " WHERE deleted = ? ORDER BY created_at DESC", Arrays.asList(Boolean.FALSE));
    }

    @Override
    public List<AgentCallAgg> countByAgentType() {
        return jdbc().query(GROUP_BY_AGENT + " WHERE deleted = ?"
                        + " AND agent_type IS NOT NULL AND agent_type <> ''"
                        + " GROUP BY agent_type ORDER BY COUNT(*) DESC",
                AGENT_CALL_AGG, Boolean.FALSE);
    }

    @Override
    public List<AgentCallAgg> countByAgentTypeForUserSince(String userId, LocalDateTime since) {
        return jdbc().query(GROUP_BY_AGENT + " WHERE deleted = ?"
                        + " AND agent_type IS NOT NULL AND agent_type <> ''"
                        + " AND user_id = ? AND updated_at >= ?"
                        + " GROUP BY agent_type ORDER BY COUNT(*) DESC",
                AGENT_CALL_AGG, Boolean.FALSE, userId, since);
    }

    @Override
    public List<AgentCallAgg> countByAgentTypeSince(LocalDateTime since) {
        return jdbc().query(GROUP_BY_AGENT + " WHERE deleted = ?"
                        + " AND agent_type IS NOT NULL AND agent_type <> ''"
                        + " AND updated_at >= ?"
                        + " GROUP BY agent_type ORDER BY COUNT(*) DESC",
                AGENT_CALL_AGG, Boolean.FALSE, since);
    }

    @Override
    public List<AgentCallAgg> countReportConversationsByAgent(LocalDateTime since) {
        return jdbc().query(GROUP_BY_AGENT + " WHERE " + REPORT_FILTER + " AND created_at >= ?"
                        + " GROUP BY agent_type ORDER BY COUNT(*) DESC",
                AGENT_CALL_AGG, Boolean.FALSE, since);
    }

    @Override
    public List<ConversationEntity> findReportConversations(LocalDateTime since) {
        return query(selectSql() + " WHERE " + REPORT_FILTER
                + " AND messages IS NOT NULL AND created_at >= ? ORDER BY created_at DESC",
                Arrays.asList(Boolean.FALSE, since));
    }

    private record AgentCallAggImpl(String agentType, Long cnt) implements AgentCallAgg {
        @Override
        public String getAgentType() {
            return agentType;
        }

        @Override
        public Long getCnt() {
            return cnt;
        }
    }
}
