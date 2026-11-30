/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.AppConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * AppConfigRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface AppConfigRepository extends JpaRepository<AppConfig, String> {
}
