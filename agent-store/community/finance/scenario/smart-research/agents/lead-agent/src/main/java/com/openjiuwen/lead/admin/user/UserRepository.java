/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.user;

import java.util.List;
import java.util.Optional;

/**
 * 用户 Repository。
 * 
 * <p><b>持久化实现</b>：{@link UserRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface UserRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    UserEntity save(UserEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<UserEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<UserEntity> findAll();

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
    void delete(UserEntity entity);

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
     * 按用户名精确查询（登录校验用）。用户名唯一约束由业务保证；多于一行时抛异常（同原派生查询语义）。 
     *
     * @param username 用户名。
     * @return 返回用户名对应的结果。
     */
    UserEntity findByUsername(String username);
}
