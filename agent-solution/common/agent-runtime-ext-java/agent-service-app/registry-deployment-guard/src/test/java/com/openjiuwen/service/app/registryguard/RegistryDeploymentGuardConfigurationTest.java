/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.registryguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Tests of the deployment guard assembly (FEAT-062 L2 §4.7/§6.4): discovery
 * enabled without a catalog source fails the startup with deployment
 * guidance, while the switch off, absent, or satisfied-by-source
 * configurations all start.
 *
 * @since 0.1.4
 */
class RegistryDeploymentGuardConfigurationTest {
    @Test
    void enabledDiscoveryWithoutSourceFailsFastWithDeploymentGuidance() {
        runner().withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("no RemoteCatalogSource bean is present")
                            .hasMessageContaining("agent-service-app-direct-registry");
                });
    }

    @Test
    void enabledDiscoveryWithSourceStarts() {
        runner().withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true")
                .withBean(RemoteCatalogSource.class, () -> mock(RemoteCatalogSource.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean("registryDeploymentGuard"))
                            .isInstanceOf(SmartInitializingSingleton.class);
                });
    }

    @Test
    void switchOffWithoutSourceStarts() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean("registryDeploymentGuard"))
                    .isInstanceOf(SmartInitializingSingleton.class);
        });
    }

    @Test
    void explicitlyDisabledDiscoveryWithoutSourceStarts() {
        runner().withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RegistryDeploymentGuardConfiguration.class));
    }
}
