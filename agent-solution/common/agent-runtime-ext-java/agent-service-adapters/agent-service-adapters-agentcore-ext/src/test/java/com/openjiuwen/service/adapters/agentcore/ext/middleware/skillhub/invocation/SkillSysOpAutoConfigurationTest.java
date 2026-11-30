/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The invocation guard is part of the SkillHub publication chain and must not load when the feature
 * is disabled.
 *
 * @since 2026-10-28
 */
class SkillSysOpAutoConfigurationTest {
    private static final String PREFIX = "openjiuwen.service.middleware.skillhub";

    @Test
    void invocationGuardIsNotLoadedWhenSkillHubIsDisabled() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SkillSysOpAutoConfiguration.class))
                .withPropertyValues(PREFIX + ".enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(LocalSysOpFallback.class);
                    assertThat(context).doesNotHaveBean(SkillRefreshGate.class);
                    assertThat(context).doesNotHaveBean(SkillInvocationGuard.class);
                });
    }

    @Test
    void invocationGuardLoadsWhenSkillHubIsEnabled() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SkillSysOpAutoConfiguration.class))
                .withPropertyValues(PREFIX + ".enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(LocalSysOpFallback.class);
                    assertThat(context).hasSingleBean(SkillRefreshGate.class);
                    assertThat(context).hasSingleBean(SkillInvocationGuard.class);
                });
    }
}
