/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link ReportWritingStatsRepository} 的 JdbcTemplate 实现（report_writing_stats 表，15 列）。
 *
 * <p>主键 {@code id} 是 {@code BIGINT AUTO_INCREMENT}（原 {@code @GeneratedValue(IDENTITY)}）⇒
 * 构造器最后一个参数传 {@code true}：INSERT 不写 id 列并回填实体。
 *
 * <p>{@code listSessions} 的「join conversation 取报告标题」原为 JPQL 的相关子查询
 * （{@code (SELECT c.title FROM ConversationEntity c WHERE c.id = t.sessionId)}），
 * 转标准 SQL 后仍是相关标量子查询，语义不变；两个字段都投影出来由调用方合并。
 *
 * @since v1.0.0
 */
@Repository
public class ReportWritingStatsRepositoryImpl extends JdbcDao<ReportWritingStatsEntity, Long>
        implements ReportWritingStatsRepository {
    private static final String TABLE = "report_writing_stats";

    /** 9 个 SUM 聚合列（报告级与章节级共用）。 */
    private static final String SUM_COLS =
            "COALESCE(SUM(total_tokens), 0) AS total_tokens, "
            + "COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens, "
            + "COALESCE(SUM(completion_tokens), 0) AS completion_tokens, "
            + "COALESCE(SUM(reasoning_tokens), 0) AS reasoning_tokens, "
            + "COALESCE(SUM(model_calls), 0) AS model_calls, "
            + "COALESCE(SUM(model_duration_ms), 0) AS model_duration_ms, "
            + "COALESCE(SUM(tool_calls), 0) AS tool_calls, "
            + "COALESCE(SUM(tool_duration_ms), 0) AS tool_duration_ms, "
            + "COALESCE(SUM(total_duration_ms), 0) AS total_duration_ms";

    private static final Col<ReportWritingStatsEntity, Long> ID =
            Col.of("id", Long.class, ReportWritingStatsEntity::getId, ReportWritingStatsEntity::setId);

    private static final List<Col<ReportWritingStatsEntity, ?>> COLS = List.of(
            ID,
            Col.of("session_id", String.class,
                    ReportWritingStatsEntity::getSessionId, ReportWritingStatsEntity::setSessionId),
            Col.of("chapter_num", int.class,
                    ReportWritingStatsEntity::getChapterNum, ReportWritingStatsEntity::setChapterNum),
            Col.of("chapter_name", String.class,
                    ReportWritingStatsEntity::getChapterName, ReportWritingStatsEntity::setChapterName),
            Col.of("model", String.class,
                    ReportWritingStatsEntity::getModel, ReportWritingStatsEntity::setModel),
            Col.of("prompt_tokens", long.class,
                    ReportWritingStatsEntity::getPromptTokens, ReportWritingStatsEntity::setPromptTokens),
            Col.of("completion_tokens", long.class,
                    ReportWritingStatsEntity::getCompletionTokens,
                    ReportWritingStatsEntity::setCompletionTokens),
            Col.of("reasoning_tokens", long.class,
                    ReportWritingStatsEntity::getReasoningTokens,
                    ReportWritingStatsEntity::setReasoningTokens),
            Col.of("total_tokens", long.class,
                    ReportWritingStatsEntity::getTotalTokens, ReportWritingStatsEntity::setTotalTokens),
            Col.of("model_calls", int.class,
                    ReportWritingStatsEntity::getModelCalls, ReportWritingStatsEntity::setModelCalls),
            Col.of("model_duration_ms", long.class,
                    ReportWritingStatsEntity::getModelDurationMs,
                    ReportWritingStatsEntity::setModelDurationMs),
            Col.of("tool_calls", int.class,
                    ReportWritingStatsEntity::getToolCalls, ReportWritingStatsEntity::setToolCalls),
            Col.of("tool_duration_ms", long.class,
                    ReportWritingStatsEntity::getToolDurationMs,
                    ReportWritingStatsEntity::setToolDurationMs),
            Col.of("total_duration_ms", long.class,
                    ReportWritingStatsEntity::getTotalDurationMs,
                    ReportWritingStatsEntity::setTotalDurationMs),
            Col.createdAt("created_at", LocalDateTime.class,
                    ReportWritingStatsEntity::getCreatedAt, ReportWritingStatsEntity::setCreatedAt));

    // ---------------------------------------------------------------- 投影 RowMapper（显式，按别名取值）

    private static final RowMapper<ReportAgg> REPORT_AGG = (rs, i) -> readReportAgg(rs, true);

    /**
     * 章节级聚合用：原 JPQL 的 {@code aggregateBySessionChapter} <b>没有 model 投影</b>
     * ⇒ 结果集的 model 恒为 null（原 Spring Data 接口投影在缺列时返回 null）。
     * 这里显式区分，不能复用 {@link #REPORT_AGG}——它会去读不存在的列，H2 直接抛
     * {@code Column "model" not found}（2026-10-24 实锤）。
     */
    private static final RowMapper<ReportAgg> REPORT_AGG_NO_MODEL = (rs, i) -> readReportAgg(rs, false);

    private static final RowMapper<ChapterAgg> CHAPTER_AGG = (rs, i) -> new ChapterAggImpl(
            rs.getInt("chapter_num"), rs.getString("chapter_name"), rs.getString("model"),
            rs.getLong("total_tokens"), rs.getLong("prompt_tokens"), rs.getLong("completion_tokens"),
            rs.getLong("reasoning_tokens"), rs.getLong("model_calls"), rs.getLong("model_duration_ms"),
            rs.getLong("tool_calls"), rs.getLong("tool_duration_ms"), rs.getLong("total_duration_ms"));

    private static final RowMapper<SessionAgg> SESSION_AGG = (rs, i) -> new SessionAggImpl(
            rs.getString("session_id"), rs.getString("title"), rs.getString("report_subject"),
            rs.getLong("total_tokens"), rs.getLong("model_calls"), rs.getLong("tool_calls"),
            rs.getLong("total_duration_ms"),
            rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime());

    public ReportWritingStatsRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, TABLE, COLS, ID, ReportWritingStatsEntity::new,
                ReportWritingStatsEntity::getId, ReportWritingStatsEntity::setId, true);
    }

    // ---------------------------------------------------------------- 聚合查询

    @Override
    public ReportAgg aggregateBySession(String sessionId) {
        List<ReportAgg> rows = jdbc().query(
                "SELECT " + SUM_COLS + ", MAX(model) AS model FROM " + TABLE + " WHERE session_id = ?",
                REPORT_AGG, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public ReportAgg aggregateBySessionChapter(String sessionId, int chapterNum) {
        List<ReportAgg> rows = jdbc().query(
                "SELECT " + SUM_COLS + " FROM " + TABLE
                        + " WHERE session_id = ? AND chapter_num = ?",
                REPORT_AGG_NO_MODEL, sessionId, chapterNum);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<ChapterAgg> chaptersBySession(String sessionId) {
        return jdbc().query(
                "SELECT chapter_num AS chapter_num, MAX(chapter_name) AS chapter_name, "
                        + "MAX(model) AS model, " + SUM_COLS
                        + " FROM " + TABLE + " WHERE session_id = ?"
                        + " GROUP BY chapter_num ORDER BY chapter_num",
                CHAPTER_AGG, sessionId);
    }

    @Override
    public List<SessionAgg> listSessions(LocalDateTime since) {
        return jdbc().query(
                "SELECT t.session_id AS session_id, "
                        + "COALESCE(SUM(t.total_tokens), 0) AS total_tokens, "
                        + "COALESCE(SUM(t.model_calls), 0) AS model_calls, "
                        + "COALESCE(SUM(t.tool_calls), 0) AS tool_calls, "
                        + "COALESCE(SUM(t.total_duration_ms), 0) AS total_duration_ms, "
                        + "MAX(t.created_at) AS updated_at, "
                        + "(SELECT c.title FROM conversation c WHERE c.id = t.session_id) AS title, "
                        + "(SELECT c.report_subject FROM conversation c WHERE c.id = t.session_id)"
                        + " AS report_subject "
                        + "FROM " + TABLE + " t WHERE t.created_at >= ? "
                        + "GROUP BY t.session_id ORDER BY MAX(t.created_at) DESC",
                SESSION_AGG, since);
    }

    private static ReportAgg readReportAgg(java.sql.ResultSet rs, boolean hasModel) throws java.sql.SQLException {
        return new ReportAggImpl(
                rs.getLong("total_tokens"), rs.getLong("prompt_tokens"), rs.getLong("completion_tokens"),
                rs.getLong("reasoning_tokens"), rs.getLong("model_calls"), rs.getLong("model_duration_ms"),
                rs.getLong("tool_calls"), rs.getLong("tool_duration_ms"), rs.getLong("total_duration_ms"),
                hasModel ? rs.getString("model") : null);
    }

    private record ReportAggImpl(long totalTokens, long promptTokens, long completionTokens,
                                long reasoningTokens, long modelCalls, long modelDurationMs,
                                long toolCalls, long toolDurationMs, long totalDurationMs,
                                String model) implements ReportAgg {
        @Override
        public long getTotalTokens() {
            return totalTokens;
        }

        @Override
        public long getPromptTokens() {
            return promptTokens;
        }

        @Override
        public long getCompletionTokens() {
            return completionTokens;
        }

        @Override
        public long getReasoningTokens() {
            return reasoningTokens;
        }

        @Override
        public long getModelCalls() {
            return modelCalls;
        }

        @Override
        public long getModelDurationMs() {
            return modelDurationMs;
        }

        @Override
        public long getToolCalls() {
            return toolCalls;
        }

        @Override
        public long getToolDurationMs() {
            return toolDurationMs;
        }

        @Override
        public long getTotalDurationMs() {
            return totalDurationMs;
        }

        @Override
        public String getModel() {
            return model;
        }
    }

    private record ChapterAggImpl(int chapterNum, String chapterName, String model,
                                long totalTokens, long promptTokens, long completionTokens,
                                long reasoningTokens, long modelCalls, long modelDurationMs,
                                long toolCalls, long toolDurationMs, long totalDurationMs)
            implements ChapterAgg {
        @Override
        public int getChapterNum() {
            return chapterNum;
        }

        @Override
        public String getChapterName() {
            return chapterName;
        }

        @Override
        public String getModel() {
            return model;
        }

        @Override
        public long getTotalTokens() {
            return totalTokens;
        }

        @Override
        public long getPromptTokens() {
            return promptTokens;
        }

        @Override
        public long getCompletionTokens() {
            return completionTokens;
        }

        @Override
        public long getReasoningTokens() {
            return reasoningTokens;
        }

        @Override
        public long getModelCalls() {
            return modelCalls;
        }

        @Override
        public long getModelDurationMs() {
            return modelDurationMs;
        }

        @Override
        public long getToolCalls() {
            return toolCalls;
        }

        @Override
        public long getToolDurationMs() {
            return toolDurationMs;
        }

        @Override
        public long getTotalDurationMs() {
            return totalDurationMs;
        }
    }

    private record SessionAggImpl(String sessionId, String title, String reportSubject,
                                long totalTokens, long modelCalls, long toolCalls,
                                long totalDurationMs, LocalDateTime updatedAt) implements SessionAgg {
        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public String getTitle() {
            return title;
        }

        @Override
        public String getReportSubject() {
            return reportSubject;
        }

        @Override
        public long getTotalTokens() {
            return totalTokens;
        }

        @Override
        public long getModelCalls() {
            return modelCalls;
        }

        @Override
        public long getToolCalls() {
            return toolCalls;
        }

        @Override
        public long getTotalDurationMs() {
            return totalDurationMs;
        }

        @Override
        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }
    }
}
