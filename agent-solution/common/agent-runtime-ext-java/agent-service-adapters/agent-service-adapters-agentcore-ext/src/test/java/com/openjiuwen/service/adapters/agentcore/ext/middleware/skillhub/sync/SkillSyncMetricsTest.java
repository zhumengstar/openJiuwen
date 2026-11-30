/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.filter;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

/**
 * Metric labels stay bounded and a partial round never replaces the last successful report.
 *
 * @since 2026-10-23
 */
class SkillSyncMetricsTest {
    @Test
    void metricsUseBoundedLabelsAndPartialDoesNotReplaceLastSuccess() throws Exception {
        try (
                var reader = InMemoryMetricReader.create(); var provider = SdkMeterProvider.builder()
                .registerMetricReader(reader).build(); var metrics = new SkillSyncMetrics(telemetry(provider))) {
            var report = mock(SkillSyncReport.class);
            when(report.result()).thenReturn("SUCCESS");
            when(report.triggerSource()).thenReturn("MANUAL");
            when(report.completedAt()).thenReturn(Instant.ofEpochSecond(100));
            when(report.installedCount()).thenReturn(2);
            when(report.failedItems()).thenReturn(List.of());
            when(report.durationMillis()).thenReturn(500L);
            metrics.started();
            metrics.completed(report);
            when(report.result()).thenReturn("PARTIAL");
            when(report.completedAt()).thenReturn(Instant.ofEpochSecond(200));
            metrics.started();
            metrics.completed(report);
            var all = reader.collectAllMetrics();
            assertThat(all).extracting(metric -> metric.getName())
                    .contains(
                    "skillhub.sync.runs", "skillhub.sync.duration", "skillhub.sync.inflight",
                    "skillhub.skills.installed", "skillhub.sync.last_success_timestamp");
            var last = all.stream().filter(metric -> "skillhub.sync.last_success_timestamp".equals(metric.getName()))
                    .findFirst().orElseThrow();
            assertThat(last.getLongGaugeData().getPoints()).singleElement()
                    .satisfies(point -> assertThat(point.getValue()).isEqualTo(100));
            var runs = all.stream().filter(metric -> "skillhub.sync.runs".equals(metric.getName())).findFirst()
                    .orElseThrow();
            assertThat(runs.getLongSumData().getPoints())
                    .allSatisfy(
                    point -> assertThat(point.getAttributes().asMap().keySet())
                    .allSatisfy(key -> assertThat(key.getKey()).isIn("source", "result")));
        }
    }

    @Test
    void failureMetricsUseTheStableFailureReasonOnly() throws Exception {
        try (
                var reader = InMemoryMetricReader.create(); var provider = SdkMeterProvider.builder()
                .registerMetricReader(reader).build(); var metrics = new SkillSyncMetrics(telemetry(provider))) {
            var report = mock(SkillSyncReport.class);
            when(report.result()).thenReturn("FAILED");
            when(report.triggerSource()).thenReturn("MANUAL");
            when(report.completedAt()).thenReturn(Instant.ofEpochSecond(100));
            when(report.installedCount()).thenReturn(0);
            when(report.failedItems()).thenReturn(List.of());
            when(report.durationMillis()).thenReturn(10L);
            when(report.failureStage()).thenReturn("CONFIG");
            when(report.failureReason()).thenReturn("CONFIG_INVALID_VERSION_RULES");

            metrics.completed(report);

            var failures = reader.collectAllMetrics().stream()
                    .filter(metric -> "skillhub.sync.failures".equals(metric.getName()))
                    .findFirst().orElseThrow();
            assertThat(failures.getLongSumData().getPoints()).singleElement().satisfies(point -> {
                var attributes = point.getAttributes().asMap();
                assertThat(attributes).containsEntry(
                        io.opentelemetry.api.common.AttributeKey.stringKey("phase"), "CONFIG");
                assertThat(attributes).containsEntry(
                        io.opentelemetry.api.common.AttributeKey.stringKey("category"),
                        "CONFIG_INVALID_VERSION_RULES");
            });
        }
    }

    private OpenTelemetry telemetry(SdkMeterProvider provider) {
        OpenTelemetry telemetry = mock(OpenTelemetry.class);
        when(telemetry.getMeter("com.openjiuwen.skillhub.sync"))
                .thenReturn(provider.get("com.openjiuwen.skillhub.sync"));
        return telemetry;
    }
}
