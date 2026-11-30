/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import java.util.List;
import java.util.Optional;

/**
 * 章耗时记录仓库（§10.5 ETA 中位数聚合数据源）。
 * 
 * <p><b>持久化实现</b>：{@link ChapterDurationRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 * 
 * <p>原 JPQL 里的 {@code LIMIT :limit} 是 <b>Hibernate 的 HQL 扩展</b>（JPQL 标准没有 LIMIT），
 * 转标准 SQL 后 {@code LIMIT ?} 在 MySQL 与 H2 都直接可用。
 *
 * @since v1.0.0
 */
public interface ChapterDurationRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    ChapterDurationEntity save(ChapterDurationEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<ChapterDurationEntity> findById(Long id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<ChapterDurationEntity> findAll();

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
    void delete(ChapterDurationEntity entity);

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
     * 取某 skill 近 limit 条耗时（按时间倒序），供中位数计算。无 skill 时按 agentId 兜底。 
     *
     * @param skill 技能。
     * @param limit 上限。
     * @return 返回处理结果。
     */
    List<Long> findRecentDurationsBySkill(String skill, int limit);

    /**
     * 取某 agentId 全部 skill 近 limit 条（首次某 skill 无历史时兜底）。 
     *
     * @param agentId 智能体ID。
     * @param limit 上限。
     * @return 返回处理结果。
     */
    List<Long> findRecentDurationsByAgent(String agentId, int limit);
}
