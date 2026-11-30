/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.ModelConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * ModelConfigRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface ModelConfigRepository extends JpaRepository<ModelConfig, Integer> {
    /**
     * findByOrderByIdAsc.
     *
     * @return result
     */
    List<ModelConfig> findByOrderByIdAsc();

    /**
     * 按 role 查全量行（无 enabled 过滤），供管理端批量降级使用。
     * 刻意不提供 {@code Optional findByRoleAndEnabledTrue}：脏数据下同 role 可命中多行，
     * Optional 派生查询会抛 IncorrectResultSizeDataAccessException（管理写操作 500）。
     */
    List<ModelConfig> findByRole(String role);
}
