/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import java.util.List;
import java.util.Optional;

/**
 * 用户知识库 Repository。
 * 
 * <p><b>持久化实现</b>：{@link UserKnowledgeBaseRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface UserKnowledgeBaseRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    UserKnowledgeBaseEntity save(UserKnowledgeBaseEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<UserKnowledgeBaseEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<UserKnowledgeBaseEntity> findAll();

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
    void delete(UserKnowledgeBaseEntity entity);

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
     * 按用户 ID 和状态查找。 
     *
     * @param userId 用户ID。
     * @param status 状态。
     * @return 返回处理结果。
     */
    List<UserKnowledgeBaseEntity> findByUserIdAndStatus(String userId, String status);

    /**
     * 按名称和状态查找（用于检索时统一查找）。多于一行时抛异常（同原派生查询语义）。 
     *
     * @param name 名称。
     * @param status 状态。
     * @return 返回处理结果。
     */
    UserKnowledgeBaseEntity findByNameAndStatus(String name, String status);
}
