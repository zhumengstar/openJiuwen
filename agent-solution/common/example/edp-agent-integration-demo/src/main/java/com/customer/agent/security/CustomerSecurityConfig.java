/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.security;

import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 细粒度鉴权 SPI 注册。
 *
 * <p>默认不生效，仅当 {@code openjiuwen.service.security.auth.enabled=true} 时注册
 * {@link FineGrainedAuthorizer}，与 runtime 的 {@code AuthAutoConfiguration} 条件装配保持一致。
 *
 * @since 0.1.2
 */
@Configuration
@ConditionalOnProperty(prefix = "openjiuwen.service.security.auth",
        name = "enabled", havingValue = "true")
public class CustomerSecurityConfig {
    /**
     * Creates the demo authorizer that requires a non-empty user ID header.
     *
     * @return the demo fine-grained authorizer
     */
    @Bean
    public FineGrainedAuthorizer fineGrainedAuthorizer() {
        return request -> {
            String userId = request.userId();
            return (userId == null || userId.isBlank())
                    ? AuthorizationResult.deny("X-User-ID header is required")
                    : AuthorizationResult.allow();
        };
    }
}
