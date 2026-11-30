/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.McpServer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * McpServerRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface McpServerRepository extends JpaRepository<McpServer, Integer> {
    /**
     * findByOrderByIdAsc.
     *
     * @return result
     */
    List<McpServer> findByOrderByIdAsc();

    /**
     * findByEnabledTrue.
     *
     * @return result
     */
    List<McpServer> findByEnabledTrue();
}
