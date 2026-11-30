/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ConcurrencyProperties;

import org.junit.jupiter.api.Test;

/**
 * DFX-002 单元测试补充：{@link ConcurrencyProperties} 的绑定语义边界（F-03）。
 *
 * <p>迁自上游 agent-service-adapters-agentcore-ext 模块的单元测试补充，
 * 落盘位置为本 demo 的 concurrency-agent-runtime 模块（不落上游 production 的 src/test）。
 */
class ExtConcurrencyPropertiesTest {
    @Test
    void bindsZeroAndNegativeValuesWithoutValidation() {
        // F-03: ConcurrencyProperties is a plain POJO — no validation on bind.
        // 0 and negative-non-minus-one values are accepted as-is; the resulting
        // admission semantics (reject-all / unlimited) are verified in
        // ExtTaskAdmissionControlTest.
        ConcurrencyProperties zero = new ConcurrencyProperties();
        zero.setMaxConcurrentTasks(0);
        assertThat(zero.getMaxConcurrentTasks()).isZero();

        ConcurrencyProperties negative = new ConcurrencyProperties();
        negative.setMaxConcurrentTasks(-2);
        assertThat(negative.getMaxConcurrentTasks()).isEqualTo(-2);
    }
}