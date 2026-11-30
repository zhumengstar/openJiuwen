/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 报告写作统计 Repository —— 落库 + 报告级聚合（MR-2 查询接口用）。
 * 
 * <p>报告级聚合 = 按 session_id SUM（报告写作全链路统计方案 2026-09-11）：一个报告的
 * 总 token / 轮次 / 大模型推理总耗时 / 工具调用总耗时 / 总用时。
 * 
 * <p><b>持久化实现</b>：{@link ReportWritingStatsRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 * 
 * <p><b>⚠️ 投影接口</b>：原 JPQL 的投影由 Spring Data 动态代理实现，此处改为显式的 record 实现类
 * ——<b>不要</b>改回 {@code BeanPropertyRowMapper}，它靠属性名反射，交付 jar 过 ProGuard 混淆后必然失效。
 *
 * @since v1.0.0
 */
public interface ReportWritingStatsRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    ReportWritingStatsEntity save(ReportWritingStatsEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<ReportWritingStatsEntity> findById(Long id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<ReportWritingStatsEntity> findAll();

    /**
     * 按主键删除。
     *
     * @param id 主键。
     */
    void deleteById(Long id);

    /**
     * 按实体主键删除。
     *
     * @param entity 待删除的实体。
     */
    void delete(ReportWritingStatsEntity entity);

    /**
     * 统计记录总数。
     *
     * @return 记录总数。
     */
    long count();

    /**
     * 判断主键是否存在。
     *
     * @param id 主键。
     * @return 存在返回 {@code true}，否则返回 {@code false}。
     */
    boolean existsById(Long id);

    /**
     * 按会话聚合（报告级）：token/轮次/耗时 SUM + 主模型（MAX）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    ReportAgg aggregateBySession(String sessionId);

    /**
     * 按会话+章聚合（章节级）。 
     *
     * @param sessionId 会话ID。
     * @param chapterNum 章节编号。
     * @return 返回处理结果。
     */
    ReportAgg aggregateBySessionChapter(String sessionId, int chapterNum);

    /**
     * 按会话+章逐章明细（报告页章节级统计，含章节名+模型）。 
     *
     * @param sessionId 会话ID。
     * @return 返回会话对应的结果。
     */
    List<ChapterAgg> chaptersBySession(String sessionId);

    /**
     * 有写作统计的会话列表（MR-2 管理面下拉/列表），按最近落库时间倒序；join conversation 取报告标题。
     * 报告标题口径（2026-10-10）：优先 conversation.report_subject（start_report 受理的模型自拟 topic /
     * set_report_title 落的用户改名），空则回落 conversation.title（用户原话，如「写下示例科技公司的尽调报告」）
     * ——与中栏报告名（report-outline 的 subject）同源。两级都在此投影出，由 controller 侧
     * {@code resolveReportTitle} 合并（不在 SQL 里写 CASE：保持与原来「两级都投影、由调用方合并」一致）。
     * 按 created_at 过滤时间范围（since），与概览页全局时间范围联动。 
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<SessionAgg> listSessions(LocalDateTime since);

    /** 报告级聚合投影（MR-2 管理面接口用）。 */
    interface ReportAgg {
        /**
         * 获取 totalTokens。
         *
         * @return 返回处理结果。
         */
        long getTotalTokens();

        /**
         * 获取 promptTokens。
         *
         * @return 返回处理结果。
         */
        long getPromptTokens();

        /**
         * 获取 completionTokens。
         *
         * @return 返回处理结果。
         */
        long getCompletionTokens();

        /**
         * 获取 reasoningTokens。
         *
         * @return 返回处理结果。
         */
        long getReasoningTokens();

        /**
         * 获取 modelCalls。
         *
         * @return 返回模型调用列表。
         */
        long getModelCalls();

        /**
         * 获取 modelDurationMs。
         *
         * @return 返回处理结果。
         */
        long getModelDurationMs();

        /**
         * 获取 toolCalls。
         *
         * @return 返回工具调用列表。
         */
        long getToolCalls();

        /**
         * 获取 toolDurationMs。
         *
         * @return 返回处理结果。
         */
        long getToolDurationMs();

        /**
         * 获取 totalDurationMs。
         *
         * @return 返回处理结果。
         */
        long getTotalDurationMs();

        /**
         * 主模型（MAX(model)，报告内可能跨模型；null=旧数据未记录）。 
         *
         * @return 返回模型。
         */
        String getModel();
    }

    /** 章节级聚合投影。 */
    interface ChapterAgg {
        /**
         * 获取 chapterNum。
         *
         * @return 返回章节编号。
         */
        int getChapterNum();

        /**
         * 章节名（MAX，旧数据 null）。 
         *
         * @return 返回章节名称。
         */
        String getChapterName();

        /**
         * 章节主模型（MAX，旧数据 null）。 
         *
         * @return 返回模型。
         */
        String getModel();

        /**
         * 获取 totalTokens。
         *
         * @return 返回处理结果。
         */
        long getTotalTokens();

        /**
         * 获取 promptTokens。
         *
         * @return 返回处理结果。
         */
        long getPromptTokens();

        /**
         * 获取 completionTokens。
         *
         * @return 返回处理结果。
         */
        long getCompletionTokens();

        /**
         * 获取 reasoningTokens。
         *
         * @return 返回处理结果。
         */
        long getReasoningTokens();

        /**
         * 获取 modelCalls。
         *
         * @return 返回模型调用列表。
         */
        long getModelCalls();

        /**
         * 获取 modelDurationMs。
         *
         * @return 返回处理结果。
         */
        long getModelDurationMs();

        /**
         * 获取 toolCalls。
         *
         * @return 返回工具调用列表。
         */
        long getToolCalls();

        /**
         * 获取 toolDurationMs。
         *
         * @return 返回处理结果。
         */
        long getToolDurationMs();

        /**
         * 获取 totalDurationMs。
         *
         * @return 返回处理结果。
         */
        long getTotalDurationMs();
    }

    /** 会话级汇总投影（MR-2 列表用）。 */
    interface SessionAgg {
        /**
         * 获取 sessionId。
         *
         * @return 返回会话ID。
         */
        String getSessionId();

        /**
         * 会话标题（conversation.title，用户原话；可能 null）。报告标题优先取 reportSubject。 
         *
         * @return 返回标题。
         */
        String getTitle();

        /**
         * 报告主题（conversation.report_subject；null=未落过 → 回落 title）。 
         *
         * @return 返回报告主题。
         */
        String getReportSubject();

        /**
         * 获取 totalTokens。
         *
         * @return 返回处理结果。
         */
        long getTotalTokens();

        /**
         * 获取 modelCalls。
         *
         * @return 返回模型调用列表。
         */
        long getModelCalls();

        /**
         * 获取 toolCalls。
         *
         * @return 返回工具调用列表。
         */
        long getToolCalls();

        /**
         * 获取 totalDurationMs。
         *
         * @return 返回处理结果。
         */
        long getTotalDurationMs();

        /**
         * 获取 updatedAt。
         *
         * @return 返回处理结果。
         */
        LocalDateTime getUpdatedAt();
    }
}
