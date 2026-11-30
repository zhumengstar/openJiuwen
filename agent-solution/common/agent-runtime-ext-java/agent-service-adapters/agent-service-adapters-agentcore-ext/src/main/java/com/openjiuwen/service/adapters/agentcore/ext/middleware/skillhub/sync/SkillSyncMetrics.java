/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.ObservableLongGauge;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded labels only; a host-provided OpenTelemetry instance owns metric export.
 *
 * @since 2026-10-23
 */
public final class SkillSyncMetrics implements AutoCloseable {
    private final LongCounter runs;
    private final LongCounter failures;
    private final DoubleHistogram duration;
    private final ObservableLongGauge inflightGauge;
    private final ObservableLongGauge installedGauge;
    private final ObservableLongGauge successGauge;
    private final AtomicLong inflight = new AtomicLong();
    private final AtomicLong installed = new AtomicLong();
    private final AtomicLong lastSuccess = new AtomicLong();

    public SkillSyncMetrics(OpenTelemetry telemetry) {
        Meter meter = telemetry.getMeter("com.openjiuwen.skillhub.sync");
        runs = meter.counterBuilder("skillhub.sync.runs").build();
        failures = meter.counterBuilder("skillhub.sync.failures").build();
        duration = meter.histogramBuilder("skillhub.sync.duration").setUnit("s").build();
        inflightGauge = meter.gaugeBuilder("skillhub.sync.inflight").ofLongs()
                .buildWithCallback(value -> value.record(inflight.get()));
        installedGauge = meter.gaugeBuilder("skillhub.skills.installed").ofLongs()
                .buildWithCallback(value -> value.record(installed.get()));
        successGauge = meter.gaugeBuilder("skillhub.sync.last_success_timestamp").ofLongs().setUnit("s")
                .buildWithCallback(value -> value.record(lastSuccess.get()));
    }

    /**
     * Marks a round as in flight.
     */
    public void started() {
        inflight.set(1);
    }

    /**
     * Records a rejected trigger and clears the in-flight gauge.
     */
    public void rejected() {
        inflight.set(0);
    }

    /**
     * Records the outcome of a finished round with bounded label values.
     *
     * @param report finished round report
     */
    public void completed(SkillSyncReport report) {
        inflight.set(0);
        installed.set(report.installedCount());
        Attributes tags = Attributes
                .of(
                AttributeKey.stringKey("source"), report.triggerSource(), AttributeKey.stringKey("result"),
                report.result());
        runs.add(1, tags);
        duration.record(report.durationMillis() / 1000d, tags);
        if (report.phaseDurationMillis() != null) {
            report.phaseDurationMillis().forEach((phase, millis) -> duration.record(millis / 1000d,
                    tags.toBuilder().put("phase", phase).build()));
        }
        if ("SUCCESS".equals(report.result())) {
            lastSuccess.set(report.completedAt().getEpochSecond());
        }
        if (report.failureReason() != null) {
            recordFailure(report.failureStage(), report.failureReason());
        }
        for (var item : report.failedItems()) {
            recordFailure("PACKAGE", item.category().name());
        }
    }

    private void recordFailure(String phase, String category) {
        failures.add(
                1,
                Attributes.of(
                AttributeKey.stringKey("phase"), phase == null ? "UNKNOWN"
                : phase, AttributeKey.stringKey("category"), category));
    }

    @Override
    public void close() {
        inflightGauge.close();
        installedGauge.close();
        successGauge.close();
    }
}
