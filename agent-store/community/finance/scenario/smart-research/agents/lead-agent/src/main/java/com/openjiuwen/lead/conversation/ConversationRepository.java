/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 对话会话 Repository。
 * 
 * <p>列表查询按 userId 过滤 + deleted=false，createdAt 倒序（对齐原型 loadThreads 后
 * sort by created_at desc）。agentType 过滤在 Service 层做（可选参数，避免组合查询方法爆炸）。
 * 
 * <p><b>持久化实现</b>：{@link ConversationRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface ConversationRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    ConversationEntity save(ConversationEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<ConversationEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<ConversationEntity> findAll();

    /**
     * 按主键删除。
     *
     * @param id 主键。
     */
    void deleteById(String id);

    /**
     * 按实体主键删除。
     *
     * @param entity 待删除的实体。
     */
    void delete(ConversationEntity entity);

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
    boolean existsById(String id);

    /**
     * 执行 findByUserIdAndDeletedFalseOrderByCreatedAtDesc 相关逻辑。
     *
     * @param userId 用户ID。
     * @return 返回处理结果。
     */
    List<ConversationEntity> findByUserIdAndDeletedFalseOrderByCreatedAtDesc(String userId);

    /**
     * 主题回落专用（P6-d，2026-10-08）：updatedAt 倒序=内容新鲜度序。章落库（upsertMessage）/
     * 重写/revise 都经 repo.save 刷 updatedAt——「最近一次同主题报告」按内容最近被更新
     * 排序，而非会话创建序（事故面 demo_tenant_004：当日 revise 过的老会话输给刚建的会话）。
     * 会话列表查询保持 createdAt 语义不变（列表现状=创建序，两方法不混用）。
     *
     * @param userId 用户ID。
     * @return 返回处理结果。
     */
    List<ConversationEntity> findByUserIdAndDeletedFalseOrderByUpdatedAtDesc(String userId);

    /**
     * 执行 findByDeletedFalseOrderByCreatedAtDesc 相关逻辑。
     *
     * @return 返回处理结果。
     */
    List<ConversationEntity> findByDeletedFalseOrderByCreatedAtDesc();

    /**
     * 按 agentType 统计会话数（deleted=false），降序 —— 欢迎页「调用次数最多 top3 智能体」数据源。 
     *
     * @return 返回智能体类型对应的结果。
     */
    List<AgentCallAgg> countByAgentType();

    /**
     * 本人近窗口按 agentType 统计会话数（deleted=false），降序 —— 欢迎页 top3「本人优先」数据源。
     * 用 updatedAt 过滤（老会话最近仍在聊的计入，优于 createdAt）。
     *
     * @param userId 用户ID。
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<AgentCallAgg> countByAgentTypeForUserSince(String userId, LocalDateTime since);

    /**
     * 全局近窗口按 agentType 统计会话数（deleted=false），降序 —— 欢迎页 top3「全局兜底」数据源。 
     *
     * @param since 起始。
     * @return 返回智能体类型起始对应的结果。
     */
    List<AgentCallAgg> countByAgentTypeSince(LocalDateTime since);

    /**
     * 报告会话数（按时间范围）—— 概览页「报告生成数」数据源。
     * 报告会话 = deleted=false 且 agentType 非空（agentType 空/NULL 为闲聊）。
     * 用 created_at 过滤时间范围（与 token-stats 一致）。
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<AgentCallAgg> countReportConversationsByAgent(LocalDateTime since);

    /**
     * 报告会话列表（按时间范围）—— 供 ReportStatsController 解析 messages JSON 算单份报告耗时。
     * 仅取 agentType 非空（报告会话）+ messages 非空，过滤闲聊。created_at 倒序。
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<ConversationEntity> findReportConversations(LocalDateTime since);

    /** 按 agentType 会话数聚合结果（agentType + 会话数）。 */
    interface AgentCallAgg {
        /**
         * 获取 agentType。
         *
         * @return 返回智能体类型。
         */
        String getAgentType();

        /**
         * 获取 cnt。
         *
         * @return 返回处理结果。
         */
        Long getCnt();
    }
}
