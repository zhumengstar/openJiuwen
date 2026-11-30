/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.RouteHandleIssuer;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Startup contract for the unified registry's required route-handle signing secret.
 */
class RouteHandleSecretConfigTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RegistryV2BackendConfig.class)
            .withBean(AgentRegistryRepository.class, () -> mock(AgentRegistryRepository.class))
            .withPropertyValues("spring.profiles.active=prod");

    @Test
    void missing_secret_fails_startup() {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("openjiuwen.registry.route-handle-secret");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void blank_secret_fails_startup(String secret) {
        runner.withPropertyValues("openjiuwen.registry.route-handle-secret=" + secret).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("openjiuwen.registry.route-handle-secret");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"openjiuwen-rdc-route-handle-dev-secret", "short-secret"})
    void public_or_short_secret_fails_startup(String secret) {
        runner.withPropertyValues("openjiuwen.registry.route-handle-secret=" + secret).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("openjiuwen.registry.route-handle-secret");
        });
    }

    @Test
    void configured_secret_verifies_handles_from_matching_issuer() {
        runner.withPropertyValues("openjiuwen.registry.route-handle-secret=startup-test-route-handle-secret-0001")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(RouteHandleIssuer.class);
                    RouteHandleIssuer issuer = context.getBean(RouteHandleIssuer.class);
                    RegistryBackend.BackendInstance instance = new RegistryBackend.BackendInstance(
                            "i-abc", "svc-1", "/rk", 100, 10, null, null, "1.0.0", "1.0.0", "agent-1");
                    String handle = new RouteHandleIssuer("startup-test-route-handle-secret-0001")
                            .issue("tenant-A", "agent-1", instance);

                    assertThat(issuer.decode(handle).instanceId()).isEqualTo("i-abc");
                });
    }
}
