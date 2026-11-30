/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Set;

/**
 * Unit tests for the registration-path policy guard (FEAT-048 L2 §3.1):
 * exactly one of push / reconciliation, 410 on the disabled path, startup
 * failure on invalid configuration.
 *
 * @since 0.1.0 (2026)
 */
class RegistrationPathGuardTest {
    @Test
    void push_enabled_guard_allows_registration() {
        RegistrationPathGuard guard = new RegistrationPathGuard(Set.of("push"));

        assertThatCode(guard::assertPushRegistrationAllowed).doesNotThrowAnyException();
        assertThat(guard.isPushRegistrationAllowed()).isTrue();
    }

    @Test
    void reconciliation_mode_answers_410_registration_disabled() {
        RegistrationPathGuard guard = new RegistrationPathGuard(Set.of("reconciliation"));

        assertThatThrownBy(guard::assertPushRegistrationAllowed)
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.REGISTRATION_DISABLED);
        assertThat(guard.isPushRegistrationAllowed()).isFalse();
    }

    @Test
    void empty_both_and_unknown_configurations_fail_startup() {
        assertThatThrownBy(() -> new RegistrationPathGuard(Set.of()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new RegistrationPathGuard(Set.of("push", "reconciliation")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");
        assertThatThrownBy(() -> new RegistrationPathGuard(Set.of("nacos-push")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown values");
    }
}
