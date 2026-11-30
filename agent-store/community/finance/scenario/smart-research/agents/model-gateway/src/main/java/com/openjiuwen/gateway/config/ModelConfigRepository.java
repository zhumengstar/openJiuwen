/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import java.util.List;
import java.util.Optional;

/**
 * 模型配置 Repository（批次1；M1 自 lead admin/model 迁入 gateway config 域，仅包名变更）。
 * 
 * <p><b>持久化实现</b>：{@link ModelConfigRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 本接口不再继承 Spring Data 的 {@code JpaRepository} —— 指定版本适配形态要求摘掉
 * {@code spring-boot-starter-data-jpa}（见《data-jpa 改造专项方案》），
 * 故原先由 Spring Data 动态代理提供的基类方法在此显式声明，签名与语义保持不变，
 * 服务层/控制层注入点零改动。
 *
 * @since v1.0.0
 */
public interface ModelConfigRepository {
    // ---- 等价 JpaRepository 基类方法（由 Impl 实现）----
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    ModelConfigEntity save(ModelConfigEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<ModelConfigEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<ModelConfigEntity> findAll();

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
    void delete(ModelConfigEntity entity);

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

    // ---- 领域查询 ----

    /**
     * 查 active 的模型（按 category 可选过滤）。 
     *
     * @param status 状态。
     * @param category 分类。
     * @return 返回处理结果。
     */
    List<ModelConfigEntity> findByStatusAndCategory(String status, String category);

    /**
     * 按状态查找。
     *
     * @param status 状态。
     * @return 返回状态对应的结果。
     */
    List<ModelConfigEntity> findByStatus(String status);

    /**
     * 查默认 active 模型（某 category 下）。 
     *
     * @param status 状态。
     * @param category 分类。
     * @return 返回处理结果。
     */
    List<ModelConfigEntity> findByStatusAndIsDefaultTrueAndCategory(String status, String category);

    /**
     * 查 roles JSON 含某角色 + active 的模型（用 LIKE 简单匹配）。 
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    List<ModelConfigEntity> findActiveByRoleContaining(String role);

    /**
     * 查默认 active 的 LLM 模型（lead-agent LlmClient 用）。 
     *
     * @return 返回处理结果。
     */
    default List<ModelConfigEntity> findDefaultActiveLlm() {
        return findByStatusAndIsDefaultTrueAndCategory("active", "llm");
    }

    /**
     * 用户自建模型（M3 BYOK：owner 维度）。 
     *
     * @param userId 用户ID。
     * @return 返回用户ID对应的结果。
     */
    List<ModelConfigEntity> findByUserId(String userId);

    /**
     * 平台开放给用户选用的 active 模型（用户面列表共享段，只读）。 
     *
     * @param status 状态。
     * @return 返回处理结果。
     */
    List<ModelConfigEntity> findByUserSelectableTrueAndStatus(String status);
}
