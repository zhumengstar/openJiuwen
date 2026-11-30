/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Settings parsing and clamping tests.
 *
 * @since 0.2.5
 */
class TrajectorySettingsTest {

    @Test
    void absentBlockResolvesToDisabledDefaults() {
        TrajectorySettings settings = TrajectorySettings.fromConfig(null);
        assertThat(settings.enabled()).isFalse();
        assertThat(settings.dbPath()).isEmpty();
        assertThat(settings.retentionDays()).isEqualTo(TrajectorySettings.DEFAULT_RETENTION_DAYS);
        assertThat(settings.queueSize()).isEqualTo(TrajectorySettings.DEFAULT_QUEUE_SIZE);
        assertThat(settings.batchSize()).isEqualTo(TrajectorySettings.DEFAULT_BATCH_SIZE);
        assertThat(settings.flushIntervalMs()).isEqualTo(TrajectorySettings.DEFAULT_FLUSH_INTERVAL_MS);
        assertThat(settings.detailMaxBytes()).isEqualTo(TrajectorySettings.DEFAULT_DETAIL_MAX_BYTES);
    }

    @Test
    void parsesEnabledBlockWithStringFlags() {
        TrajectorySettings settings = TrajectorySettings.fromConfig(Map.of(
                "enabled", "true",
                "db_path", "/tmp/traces",
                "retention_days", "30"));
        assertThat(settings.enabled()).isTrue();
        assertThat(settings.dbPath()).isEqualTo("/tmp/traces");
        assertThat(settings.retentionDays()).isEqualTo(30);
    }

    @Test
    void clampsOutOfRangeNumbers() {
        TrajectorySettings settings = TrajectorySettings.fromConfig(Map.of(
                "enabled", true,
                "queue_size", 99_999_999,
                "batch_size", -5,
                "flush_interval_ms", 999_999));
        assertThat(settings.queueSize()).isEqualTo(1 << 16);
        assertThat(settings.batchSize()).isEqualTo(1);
        assertThat(settings.flushIntervalMs()).isEqualTo(10_000);
    }
}
