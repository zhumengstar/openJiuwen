/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import java.util.List;
import java.util.Optional;

/**
 * 报告大纲实例 repository（P-1 结构确认关卡）。
 * 
 * <p>查询语义：每会话一份大纲实例（start_report 时建，确认后冻结）；
 * abandoned 草案保留 24h（超时过期清理）。
 * 
 * <p><b>持久化实现</b>：{@link OutlineInstanceRepositoryImpl}（JdbcTemplate 手写 SQL）。
 * 不再继承 Spring Data 的 {@code JpaRepository}，基类方法在此显式声明，注入点零改动。
 *
 * @since v1.0.0
 */
public interface OutlineInstanceRepository {
    /**
     * 保存实体：主键为空则新增，否则更新。
     *
     * @param entity 待保存的实体。
     * @return 保存后的实体（自增主键已回填）。
     */
    OutlineInstanceEntity save(OutlineInstanceEntity entity);

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    Optional<OutlineInstanceEntity> findById(String id);

    /**
     * 查询全部记录。
     *
     * @return 全部实体列表，不会为 {@code null}。
     */
    List<OutlineInstanceEntity> findAll();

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
    void delete(OutlineInstanceEntity entity);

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
     * 取会话的大纲实例（应有且仅有一份活跃：draft 或 frozen） 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    Optional<OutlineInstanceEntity> findFirstBySessionIdOrderByUpdatedAtDesc(String sessionId);

    /**
     * 取会话已冻结的大纲（L3 真值源——下游块划分/样板/期望节从此读） 
     *
     * @param sessionId 会话ID。
     * @param status 状态。
     * @return 返回处理结果。
     */
    Optional<OutlineInstanceEntity> findBySessionIdAndStatus(String sessionId, String status);

    /**
     * 是否已冻结（start_report 闸门判定用——已冻结则跳过闸门直接 P0） 
     *
     * @param sessionId 会话ID。
     * @return 返回布尔结果。
     */
    default boolean isFrozen(String sessionId) {
        return findBySessionIdAndStatus(sessionId, "frozen").isPresent();
    }
}
