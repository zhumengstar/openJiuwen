/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when the unified registry backend is the self store: the
 * {@code openjiuwen.registry.backend} property is unset, blank, or equal to
 * {@code self} (case-insensitive). Any other value — including unknown ones —
 * does not match, so a typo'd backend fails startup with a missing-bean error
 * instead of silently booting the wrong backend.
 *
 * <p>Gates every backend=conditionally-wired bean that touches the JDBC
 * repository chain ({@code Flyway}, {@code AgentRegistryRepository} and the
 * self MVP components), so a {@code backend=nacos} deployment starts without
 * a PostgreSQL datasource. Coexists with a {@code @ConditionalOnProperty} on
 * the same class — different condition annotations compose with AND
 * semantics.
 *
 * @since 0.1.0 (2026)
 */
public class SelfBackendCondition implements Condition {
    /**
     * Matches the self backend configuration.
     *
     * @param context the condition evaluation context
     * @param metadata the metadata of the annotated class or method
     * @return {@code true} when the backend is unset, blank, or "self"
     */
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String backend = context.getEnvironment().getProperty("openjiuwen.registry.backend", "");
        return backend.isBlank() || "self".equalsIgnoreCase(backend);
    }
}
