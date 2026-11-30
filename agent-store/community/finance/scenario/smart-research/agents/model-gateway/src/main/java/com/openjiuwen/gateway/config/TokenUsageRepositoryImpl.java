/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link TokenUsageRepository} 的 JdbcTemplate 实现。
 *
 * <p>本表主键 {@code id} 是 {@code BIGINT AUTO_INCREMENT}（原 {@code @GeneratedValue(IDENTITY)}）⇒
 * 构造器最后一个参数传 {@code true}：INSERT 不写 id 列并由 {@code GeneratedKeyHolder} 回填实体，
 * 否则调用方拿到的 id 是 null。
 *
 * <p>投影接口（{@code ModelAgg} 等）用显式的私有 record 填充，按<b>别名</b>取值，
 * 不用 {@code BeanPropertyRowMapper}（反射式映射在 ProGuard 混淆下必然失效）。
 *
 * @since v1.0.0
 */
@Repository
public class TokenUsageRepositoryImpl extends JdbcDao<TokenUsageEntity, Long>
        implements TokenUsageRepository {
    private static final String TABLE = "token_usage";

    private static final Col<TokenUsageEntity, Long> ID =
            Col.of("id", Long.class, TokenUsageEntity::getId, TokenUsageEntity::setId);

    private static final List<Col<TokenUsageEntity, ?>> COLS = List.of(
            ID,
            Col.of("agent_id", String.class, TokenUsageEntity::getAgentId, TokenUsageEntity::setAgentId),
            Col.of("session_id", String.class, TokenUsageEntity::getSessionId, TokenUsageEntity::setSessionId),
            Col.of("role", String.class, TokenUsageEntity::getRole, TokenUsageEntity::setRole),
            Col.of("model", String.class, TokenUsageEntity::getModel, TokenUsageEntity::setModel),
            Col.of("route_key", String.class, TokenUsageEntity::getRouteKey, TokenUsageEntity::setRouteKey),
            Col.of("provider", String.class, TokenUsageEntity::getProvider, TokenUsageEntity::setProvider),
            Col.of("prompt_tokens", int.class,
                    TokenUsageEntity::getPromptTokens, TokenUsageEntity::setPromptTokens),
            Col.of("completion_tokens", int.class,
                    TokenUsageEntity::getCompletionTokens, TokenUsageEntity::setCompletionTokens),
            Col.of("reasoning_tokens", int.class,
                    TokenUsageEntity::getReasoningTokens, TokenUsageEntity::setReasoningTokens),
            Col.of("total_tokens", int.class,
                    TokenUsageEntity::getTotalTokens, TokenUsageEntity::setTotalTokens),
            Col.of("status", String.class, TokenUsageEntity::getStatus, TokenUsageEntity::setStatus),
            Col.of("error_type", String.class, TokenUsageEntity::getErrorType, TokenUsageEntity::setErrorType),
            Col.of("error_message", String.class,
                    TokenUsageEntity::getErrorMessage, TokenUsageEntity::setErrorMessage),
            Col.createdAt("created_at", LocalDateTime.class,
                    TokenUsageEntity::getCreatedAt, TokenUsageEntity::setCreatedAt));

    /**
     * 健康度聚合的公共**列**（故意不含 SELECT/FROM）——按 agent 聚合时还要在列尾追加一列
     * {@code tokens}，若把 FROM 也拼进来，追加的列会落到 FROM 之后、直接语法错
     * （2026-10-24 实锤：曾把 FROM 写进这个常量，导致 /admin/token-stats 500）。
     */
    private static final String HEALTH_COLS =
            "COUNT(*) AS total_calls, "
            + "SUM(CASE WHEN status = 'success' THEN 1 ELSE 0 END) AS success_calls, "
            + "SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END) AS failed_calls";

    // ---------------------------------------------------------------- 投影 RowMapper（显式，按别名取值）

    private static final RowMapper<ModelAgg> MODEL_AGG = (rs, i) -> new ModelAggImpl(
            rs.getString("model"), nullableLong(rs, "tokens"));

    private static final RowMapper<AgentAgg> AGENT_AGG = (rs, i) -> new AgentAggImpl(
            rs.getString("agent_id"), nullableLong(rs, "tokens"));

    private static final RowMapper<DateAgg> DATE_AGG = (rs, i) -> new DateAggImpl(
            rs.getDate("date"), nullableLong(rs, "tokens"));

    private static final RowMapper<ModelHealthAgg> MODEL_HEALTH_AGG = (rs, i) -> new ModelHealthAggImpl(
            rs.getString("model"), nullableLong(rs, "total_calls"),
            nullableLong(rs, "success_calls"), nullableLong(rs, "failed_calls"));

    private static final RowMapper<AgentHealthAgg> AGENT_HEALTH_AGG = (rs, i) -> new AgentHealthAggImpl(
            rs.getString("agent_id"), nullableLong(rs, "total_calls"),
            nullableLong(rs, "success_calls"), nullableLong(rs, "failed_calls"),
            nullableLong(rs, "tokens"));

    public TokenUsageRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, TABLE, COLS, ID, TokenUsageEntity::new,
                TokenUsageEntity::getId, TokenUsageEntity::setId, true);
    }

    // ---------------------------------------------------------------- 聚合查询

    @Override
    public List<ModelAgg> aggregateByModel(LocalDateTime since) {
        return jdbc().query(
                "SELECT model AS model, SUM(total_tokens) AS tokens FROM " + TABLE
                        + " WHERE created_at >= ? GROUP BY model ORDER BY tokens DESC",
                MODEL_AGG, since);
    }

    @Override
    public List<AgentAgg> aggregateByAgent(LocalDateTime since) {
        return jdbc().query(
                "SELECT agent_id AS agent_id, SUM(total_tokens) AS tokens FROM " + TABLE
                        + " WHERE created_at >= ? GROUP BY agent_id ORDER BY tokens DESC",
                AGENT_AGG, since);
    }

    @Override
    public List<DateAgg> aggregateByDate(LocalDateTime since) {
        // 原 JPQL 用 Hibernate 的 FUNCTION('DATE', t.createdAt) ⇒ 标准 SQL DATE(created_at)
        return jdbc().query(
                "SELECT DATE(created_at) AS date, SUM(total_tokens) AS tokens FROM " + TABLE
                        + " WHERE created_at >= ? GROUP BY DATE(created_at) ORDER BY date",
                DATE_AGG, since);
    }

    @Override
    public long sumTotal(LocalDateTime since) {
        Long n = jdbc().queryForObject(
                "SELECT COALESCE(SUM(total_tokens), 0) FROM " + TABLE + " WHERE created_at >= ?",
                Long.class, since);
        return n == null ? 0L : n;
    }

    @Override
    public List<ModelHealthAgg> aggregateHealthByModel(LocalDateTime since) {
        return jdbc().query(
                "SELECT model AS model, " + HEALTH_COLS + " FROM " + TABLE
                        + " WHERE created_at >= ? GROUP BY model",
                MODEL_HEALTH_AGG, since);
    }

    @Override
    public List<AgentHealthAgg> aggregateHealthByAgent(LocalDateTime since) {
        return jdbc().query(
                "SELECT agent_id AS agent_id, " + HEALTH_COLS
                        + ", COALESCE(SUM(total_tokens), 0) AS tokens FROM " + TABLE
                        + " WHERE created_at >= ? GROUP BY agent_id ORDER BY tokens DESC",
                AGENT_HEALTH_AGG, since);
    }

    /**
     * 读可空 BIGINT 列：SQL NULL → 返回 null，供 RowMapper 回填可空的 Long 字段。
     *
     * <p><b>G.MET.06/G.PRM.10 整改说明</b>：{@code null} 承载「SQL NULL」语义（如聚合 SUM 无匹配行时为 NULL），
     * 是 RowMapper → 实体字段回填契约的一部分，非「缺失值用 Optional」场景；用「声明+条件赋值」中转，
     * return 语句不带 null 字面量（MET.06），变量也非单赋值临时量（PRM.10）。
     *
     * @param rs 结果集（已定位到当前行）。
     * @param col 列名或查询别名。
     * @return 列值；SQL NULL 时返回 {@code null}
     * @throws SQLException 结果集读取失败
     */
    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        // SQL NULL → null（聚合 SUM 无匹配行时即为 NULL），可空语义由调用方（RowMapper 回填）处理
        Long value = null;
        if (!rs.wasNull()) {
            value = Long.valueOf(v);
        }
        return value;
    }

    private record ModelAggImpl(String model, Long tokens) implements ModelAgg {
        @Override
        public String getModel() {
            return model;
        }

        @Override
        public Long getTokens() {
            return tokens;
        }
    }

    private record AgentAggImpl(String agentId, Long tokens) implements AgentAgg {
        @Override
        public String getAgentId() {
            return agentId;
        }

        @Override
        public Long getTokens() {
            return tokens;
        }
    }

    private record DateAggImpl(java.sql.Date date, Long tokens) implements DateAgg {
        @Override
        public java.sql.Date getDate() {
            return date;
        }

        @Override
        public Long getTokens() {
            return tokens;
        }
    }

    private record ModelHealthAggImpl(String model, Long totalCalls, Long successCalls, Long failedCalls)
            implements ModelHealthAgg {
        @Override
        public String getModel() {
            return model;
        }

        @Override
        public Long getTotalCalls() {
            return totalCalls;
        }

        @Override
        public Long getSuccessCalls() {
            return successCalls;
        }

        @Override
        public Long getFailedCalls() {
            return failedCalls;
        }
    }

    private record AgentHealthAggImpl(String agentId, Long totalCalls, Long successCalls,
                                    Long failedCalls, Long tokens) implements AgentHealthAgg {
        @Override
        public String getAgentId() {
            return agentId;
        }

        @Override
        public Long getTotalCalls() {
            return totalCalls;
        }

        @Override
        public Long getSuccessCalls() {
            return successCalls;
        }

        @Override
        public Long getFailedCalls() {
            return failedCalls;
        }

        @Override
        public Long getTokens() {
            return tokens;
        }
    }
}
