/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import java.util.List;
import java.util.Optional;

/**
 * 模型路由配置 Repository（M1 迁入 gateway route 域；agent_id 维度经 findByRouteKey 全取后
 * 由 RouteService 内存匹配——行数个位数，避免 JPA 复合主键与存量表结构的迁移耦合）。
 * 
 * <p><b>持久化实现</b>：{@link ModelRouteConfigRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface ModelRouteConfigRepository {
    // ---- 等价 JpaRepository 基类方法（由 Impl 实现）----
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    ModelRouteConfigEntity save(ModelRouteConfigEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<ModelRouteConfigEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<ModelRouteConfigEntity> findAll();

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
    void delete(ModelRouteConfigEntity entity);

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
     * 按路由键查找。
     *
     * @param routeKey 路由键。
     * @return 返回路由键对应的结果。
     */
    List<ModelRouteConfigEntity> findByRouteKey(String routeKey);
}
