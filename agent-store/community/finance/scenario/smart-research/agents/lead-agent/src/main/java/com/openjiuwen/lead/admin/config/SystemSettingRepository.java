/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.config;

import java.util.List;
import java.util.Optional;

/**
 * 平台级键值设置 Repository（system_setting 表）。
 * 管理端配置项（如用户库默认接入连接 userKbDefaultConnectionId）的读写通道。
 * 值的宽容读法（空白/null 归一）由消费方各自封装（default 方法在 Mockito mock 下不跑真实逻辑，放接口里反而不可测）。
 * 
 * <p><b>持久化实现</b>：{@link SystemSettingRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}——指定版本适配形态要求摘掉
 * {@code spring-boot-starter-data-jpa}（见《data-jpa 改造专项方案》），
 * 基类方法在此显式声明，签名与语义不变，注入点零改动。
 *
 * @since v1.0.0
 */
public interface SystemSettingRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    SystemSettingEntity save(SystemSettingEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<SystemSettingEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<SystemSettingEntity> findAll();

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
    void delete(SystemSettingEntity entity);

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
}
