/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Token 用量 Repository — 聚合查询(按 model/agent/日期 SUM)供概览页统计。
 * <p>按 created_at 范围过滤(range 参数),SUM(total_tokens) 聚合。
 * M1 自 lead admin/tokenusage 迁入 gateway config 域（仅包名变更）。
 * 
 * <p><b>持久化实现</b>：{@link TokenUsageRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}；原 JPQL 投影接口保留为返回类型，
 * 由 Impl 内的显式实现类填充（<b>不用</b> {@code BeanPropertyRowMapper}——它靠属性名反射，
 * 交付 jar 过 ProGuard 混淆后必然失效）。
 *
 * @since v1.0.0
 */
public interface TokenUsageRepository {
    // ---- 等价 JpaRepository 基类方法（由 Impl 实现）----
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    TokenUsageEntity save(TokenUsageEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<TokenUsageEntity> findById(Long id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<TokenUsageEntity> findAll();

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
    void delete(TokenUsageEntity entity);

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

    // ---- 聚合查询 ----

    /**
     * 按模型聚合(SUM total_tokens)。 
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<ModelAgg> aggregateByModel(LocalDateTime since);

    /**
     * 按智能体聚合。 
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<AgentAgg> aggregateByAgent(LocalDateTime since);

    /**
     * 按日期聚合(按天)。原 JPQL 用 Hibernate 的 {@code FUNCTION('DATE', t.createdAt)} ⇒ SQL {@code DATE(created_at)}。 
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<DateAgg> aggregateByDate(LocalDateTime since);

    /**
     * 总 token(SUM)。 
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    long sumTotal(LocalDateTime since);

    /**
     * 按模型聚合调用健康度（成功/失败计数）— 供模型配置页展示成功率。
     * <p>COUNT 全部调用，SUM CASE 统计 success/failed。token_usage.model 存模型 ID（如 glm-5.2），
     * 与 ModelConfigEntity.model 同字段，list() 里按 model ID 匹配注入。
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<ModelHealthAgg> aggregateHealthByModel(LocalDateTime since);

    /**
     * 按智能体聚合调用健康度（成功/失败计数 + token）— 供概览页调用次数/报告数统计。
     * <p>token_usage 是即时落库的准确数据源（AgentEntry 心跳统计重启会丢，偏低）。
     *
     * @param since 起始。
     * @return 返回处理结果。
     */
    List<AgentHealthAgg> aggregateHealthByAgent(LocalDateTime since);

    // ---- 投影接口 ----

    /** 按模型聚合的投影接口(Spring Data projection)。 */
    interface ModelAgg {
        /**
         * 获取 model。
         *
         * @return 返回模型。
         */
        String getModel();

        /**
         * 获取 tokens。
         *
         * @return 返回处理结果。
         */
        Long getTokens();
    }

    /**
     * 智能体聚合。
     */
    interface AgentAgg {
        /**
         * 获取 agentId。
         *
         * @return 返回智能体ID。
         */
        String getAgentId();

        /**
         * 获取 tokens。
         *
         * @return 返回处理结果。
         */
        Long getTokens();
    }

    /**
     * 日期聚合。
     */
    interface DateAgg {
        /**
         * 获取 date。
         *
         * @return 返回日期。
         */
        java.sql.Date getDate();

        /**
         * 获取 tokens。
         *
         * @return 返回处理结果。
         */
        Long getTokens();
    }

    /** 模型健康度投影（调用数 + 成功/失败计数）。 */
    interface ModelHealthAgg {
        /**
         * 获取 model。
         *
         * @return 返回模型。
         */
        String getModel();

        /**
         * 获取 totalCalls。
         *
         * @return 返回总数调用列表。
         */
        Long getTotalCalls();

        /**
         * 获取 successCalls。
         *
         * @return 返回成功调用列表。
         */
        Long getSuccessCalls();

        /**
         * 获取 failedCalls。
         *
         * @return 返回失败调用列表。
         */
        Long getFailedCalls();
    }

    /** 智能体健康度投影（调用数 + 成功/失败计数 + token）。 */
    interface AgentHealthAgg {
        /**
         * 获取 agentId。
         *
         * @return 返回智能体ID。
         */
        String getAgentId();

        /**
         * 获取 totalCalls。
         *
         * @return 返回总数调用列表。
         */
        Long getTotalCalls();

        /**
         * 获取 successCalls。
         *
         * @return 返回成功调用列表。
         */
        Long getSuccessCalls();

        /**
         * 获取 failedCalls。
         *
         * @return 返回失败调用列表。
         */
        Long getFailedCalls();

        /**
         * 获取 tokens。
         *
         * @return 返回处理结果。
         */
        Long getTokens();
    }
}
