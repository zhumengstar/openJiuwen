/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.registry.repository;

import com.openjiuwen.lead.registry.entity.AgentPk;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;

import java.util.List;
import java.util.Optional;

/**
 * Agent 注册 Repository（批次A 入库）。
 * 
 * <p>联合主键 agentId+endpoint（支持同 agentId 多副本/多实例）。
 * 路由查询走内存 L1（RegistryService.ConcurrentMap），不查库；
 * 注册/注销/统计刷库走本 Repository 持久化。
 * 
 * <p><b>持久化实现</b>：{@link AgentRegistrationRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface AgentRegistrationRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    AgentRegistrationEntity save(AgentRegistrationEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<AgentRegistrationEntity> findById(AgentPk id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<AgentRegistrationEntity> findAll();

    /**
     * 按主键删除。
     *
     * @param id 主键。
     */
    void deleteById(AgentPk id);

    /**
     * 按实体主键删除。
     *
     * @param entity 待删除的实体。
     */
    void delete(AgentRegistrationEntity entity);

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
    boolean existsById(AgentPk id);

    /**
     * 按状态查询（管理后台用）。 
     *
     * @param status 状态。
     * @return 返回状态对应的结果。
     */
    List<AgentRegistrationEntity> findByStatus(String status);

    /**
     * 按 agentId 查所有副本（同 agentId 多端点，前端展示/管理后台用）。 
     *
     * @param agentId 智能体ID。
     * @return 返回智能体ID对应的结果。
     */
    List<AgentRegistrationEntity> findByAgentId(String agentId);

    /**
     * 按 agentId 批量删除所有副本（注销同 agentId 全部实例）。 
     *
     * @param agentId 智能体ID。
     */
    void deleteByAgentId(String agentId);
}
