/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * DaProperties 单测：技能注册等待上限的缺省值与非正值回退。
 */
class DaPropertiesSkillsTest {
    @Test
    void registrationTimeout_defaultsAndClampsNonPositiveToDefault() {
        // Given
        DaProperties.Skills skills = new DaProperties.Skills();
        // Then：缺省 10；正值照设；0 与负值回退缺省（与 run-timeout-seconds 同款钳法）
        assertThat(skills.getRegistrationTimeoutSeconds())
                .isEqualTo(DaProperties.Skills.DEFAULT_REGISTRATION_TIMEOUT_SECONDS).isEqualTo(10L);
        skills.setRegistrationTimeoutSeconds(45L);
        assertThat(skills.getRegistrationTimeoutSeconds()).isEqualTo(45L);
        skills.setRegistrationTimeoutSeconds(0L);
        assertThat(skills.getRegistrationTimeoutSeconds()).isEqualTo(10L);
        skills.setRegistrationTimeoutSeconds(-3L);
        assertThat(skills.getRegistrationTimeoutSeconds()).isEqualTo(10L);
    }
}
