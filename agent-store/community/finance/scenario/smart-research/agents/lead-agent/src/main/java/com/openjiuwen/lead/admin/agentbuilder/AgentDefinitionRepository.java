/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import java.util.List;
import java.util.Optional;

/**
 * Agent 定义 Repository。
 * 
 * <p><b>持久化实现</b>：{@link AgentDefinitionRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 * 
 * <p><b>⚠️ 与 {@link AgentTemplateRepository} 的区别</b>：本表 {@code agent_definitions} 的
 * {@code agent_id} <b>不是</b>唯一键（同 agentId 可有 draft/published/archived 多行），
 * 所以 {@link #findByAgentId} 在结果多于一行时抛 {@code IncorrectResultSizeDataAccessException}
 * ——与原派生查询返回 {@code Optional} 时的语义一致（不是「悄悄取第一条」）。
 *
 * @since v1.0.0
 */
public interface AgentDefinitionRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    AgentDefinitionEntity save(AgentDefinitionEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<AgentDefinitionEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<AgentDefinitionEntity> findAll();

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
    void delete(AgentDefinitionEntity entity);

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
     * 按智能体ID查找。
     *
     * @param agentId 智能体ID。
     * @return 返回智能体ID对应的结果。
     */
    Optional<AgentDefinitionEntity> findByAgentId(String agentId);

    /**
     * 按状态查找。
     *
     * @param status 状态。
     * @return 返回状态对应的结果。
     */
    List<AgentDefinitionEntity> findByStatus(String status);

    /**
     * 按报告类型查找。
     *
     * @param reportType 报告类型。
     * @return 返回报告类型对应的结果。
     */
    List<AgentDefinitionEntity> findByReportType(String reportType);

    /**
     * 查找指定 agentId 的最新已发布定义 
     *
     * @param agentId 智能体ID。
     * @param status 状态。
     * @return 返回处理结果。
     */
    Optional<AgentDefinitionEntity> findFirstByAgentIdAndStatusOrderByUpdatedAtDesc(String agentId, String status);

    /**
     * 按前缀取最新已发布定义（注册实例 id = 基础id_时间戳，勾选能力落在实例上而 thread 存基础 id 时兜底用；
     *  带 status 过滤与运行时 getByAgentId 的 published 口径一致，draft 实例不算） 
     *
     * @param agentIdPrefix 智能体ID前缀。
     * @param status 状态。
     * @return 返回处理结果。
     */
    Optional<AgentDefinitionEntity> findFirstByAgentIdStartingWithAndStatusOrderByUpdatedAtDesc(
            String agentIdPrefix, String status);

    /**
     * 按前缀取最新定义（注册实例 id = 基础id_时间戳，勾选能力落在实例上而 thread 存基础 id 时兜底用） 
     *
     * @param agentIdPrefix 智能体ID前缀。
     * @return 返回处理结果。
     */
    Optional<AgentDefinitionEntity> findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(String agentIdPrefix);
}
