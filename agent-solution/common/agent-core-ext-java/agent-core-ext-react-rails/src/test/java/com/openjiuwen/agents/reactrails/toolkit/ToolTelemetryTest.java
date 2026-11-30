/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 遥测出生法契约测试——三分独立 + 药方分族方向。
 *
 * <p>承重判据（issue #404 验收细化的 DA 落地）：三类失败各自计数互不污染
 * （旧实现单计数器混算是实测事故源）；三条药方互不相同且方向正确
 * （4xx→修正输入、瞬断→可重试、429→退避换步——不许出现反向建议）。</p>
 */
class ToolTelemetryTest {
    @Test
    void threeFailureFamiliesCountIndependently() {
        ToolTelemetry telemetry = new ToolTelemetry();
        telemetry.recordMalformed("kb_search", "q");
        telemetry.recordMalformed("expand", "t");
        telemetry.recordTransport("kb_search", "timeout");
        telemetry.recordRateLimitExhausted("kb_search", "3 attempts");

        assertThat(telemetry.malformedRequests()).isEqualTo(2L);
        assertThat(telemetry.transportFailures()).isEqualTo(1L);
        assertThat(telemetry.rateLimitExhaustions()).isEqualTo(1L);
        assertThat(telemetry.successes()).isZero();
    }

    @Test
    void successCounterReconcilesWithDeliveries() {
        ToolTelemetry telemetry = new ToolTelemetry();
        telemetry.recordSuccess();
        telemetry.recordSuccess();
        telemetry.recordTransport("kb_search", "reset");

        assertThat(telemetry.successes()).isEqualTo(2L);
        assertThat(telemetry.successes() + telemetry.transportFailures()
                + telemetry.malformedRequests() + telemetry.rateLimitExhaustions()).isEqualTo(3L);
    }

    @Test
    void adviceTextsAreDistinctAndDirectionallyCorrect() {
        assertThat(ToolTelemetry.ADVICE_MALFORMED).contains("shorten or split");
        assertThat(ToolTelemetry.ADVICE_TRANSPORT).contains("retrying the same request");
        assertThat(ToolTelemetry.ADVICE_RATE_LIMIT).contains("continue with other steps");
        assertThat(ToolTelemetry.ADVICE_MALFORMED).isNotEqualTo(ToolTelemetry.ADVICE_TRANSPORT);
        assertThat(ToolTelemetry.ADVICE_TRANSPORT).isNotEqualTo(ToolTelemetry.ADVICE_RATE_LIMIT);
    }

    @Test
    void instancesDoNotShareState() {
        ToolTelemetry first = new ToolTelemetry();
        ToolTelemetry second = new ToolTelemetry();
        first.recordMalformed("kb_search", "q");

        assertThat(second.malformedRequests()).isZero();
    }
}
