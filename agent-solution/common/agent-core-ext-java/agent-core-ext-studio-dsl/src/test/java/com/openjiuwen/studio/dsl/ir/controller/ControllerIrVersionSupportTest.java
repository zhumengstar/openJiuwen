/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * ControllerIrVersionSupport 测试（FEAT-031 §7）：仅锁定的 0.6.0 版本受支持，其余版本与 null 均拒绝。
 *
 * @since 0.1.2
 */
class ControllerIrVersionSupportTest {
    @Test
    void supportsLockedVersion() {
        assertThat(ControllerIrVersionSupport.supports("0.6.0")).isTrue();
    }

    @Test
    void rejectsOtherVersions() {
        assertThat(ControllerIrVersionSupport.supports("0.7.0")).isFalse();
        assertThat(ControllerIrVersionSupport.supports("0.6.1")).isFalse();
    }

    @Test
    void rejectsNull() {
        assertThat(ControllerIrVersionSupport.supports(null)).isFalse();
    }
}
