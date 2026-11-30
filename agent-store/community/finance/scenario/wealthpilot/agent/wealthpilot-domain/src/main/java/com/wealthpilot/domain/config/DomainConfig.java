/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * Domain-layer Spring configuration (JPA repositories).
 *
 * @since 2026
 */
@Configuration
@EnableJpaRepositories(basePackages = "com.wealthpilot.domain.repository")
public class DomainConfig {
}
