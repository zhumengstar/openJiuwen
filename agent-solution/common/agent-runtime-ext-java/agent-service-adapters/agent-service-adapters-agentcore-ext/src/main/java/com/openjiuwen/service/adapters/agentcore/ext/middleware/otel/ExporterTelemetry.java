/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.metrics.ObservableDoubleMeasurement;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内 Trace 导出可靠性指标（{@code openjiuwen.otel.exporter.*}）。
 *
 * <p>只统计 runtime → OTel Collector 这一段：batch 最终成功/失败次数，以及最近一次成功的时刻。
 * 成功仅表示 Collector 接收端返回成功，不代表客户后端已落库。</p>
 *
 * <p>累计语义：Counter 与最近成功时刻仅存在于当前进程的 SDK 聚合状态，runtime 重启后从零开始，
 * 由 Resource 的 {@code service.instance.id} 区分实例。不做磁盘队列，也不做 Redis 持久化。
 * 指标属性一律为低基数维度，不附加 {@code trace_id}/{@code span_id}/{@code task_id}/异常消息/endpoint。</p>
 *
 * @since 2026-10-21
 */
public final class ExporterTelemetry {
    /** 自定义指标的 instrumentation scope 名。 */
    static final String INSTRUMENTATION_SCOPE = "openjiuwen.runtime.otel.exporter";

    /** batch 终态计数指标名。 */
    static final String BATCHES_METRIC = "openjiuwen.otel.exporter.batches";

    /** 最近一次 batch 成功导出时刻的指标名。 */
    static final String LAST_SUCCESS_METRIC = "openjiuwen.otel.exporter.last_success_timestamp";

    /** batch 终态结果属性键。 */
    static final AttributeKey<String> RESULT = AttributeKey.stringKey("result");

    static final String RESULT_SUCCESS = "success";
    static final String RESULT_FAILURE = "failure";

    private static final String BATCH_UNIT = "{batch}";
    private static final String SECOND_UNIT = "s";
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final LongCounter batches;

    /** 最近一次成功导出时刻；为 null 表示进程内尚无成功，此时 Gauge 不产生数据点。 */
    private final AtomicReference<Instant> lastSuccess = new AtomicReference<>();

    ExporterTelemetry(LongCounter batches) {
        this.batches = batches;
    }

    /**
     * 在当前 MeterProvider 上注册导出可靠性指标。
     *
     * <p>last-success Gauge 采用回调采集：进程内尚无成功导出时不产生数据点。</p>
     *
     * @param meterProvider 与 BatchSpanProcessor SDK 自观测共用的 MeterProvider
     * @return 已注册 instruments 的遥测句柄
     */
    public static ExporterTelemetry create(MeterProvider meterProvider) {
        Meter meter = meterProvider.get(INSTRUMENTATION_SCOPE);
        LongCounter batches = meter.counterBuilder(BATCHES_METRIC)
                .setUnit(BATCH_UNIT)
                .setDescription("Number of trace export batches that reached a terminal outcome.")
                .build();
        ExporterTelemetry telemetry = new ExporterTelemetry(batches);
        meter.gaugeBuilder(LAST_SUCCESS_METRIC)
                .setUnit(SECOND_UNIT)
                .setDescription("Unix epoch seconds of the most recent successful trace batch export.")
                .buildWithCallback(measurement -> telemetry.observeLastSuccess(measurement));
        return telemetry;
    }

    /**
     * 记录一个最终成功的 Trace batch，并刷新最近成功时刻。
     *
     * @param successTime batch 终态判定为成功的时刻；为 null 时取当前时刻
     */
    public void recordBatchSuccess(Instant successTime) {
        batches.add(1L, Attributes.of(RESULT, RESULT_SUCCESS));
        lastSuccess.set(successTime == null ? Instant.now() : successTime);
    }

    /**
     * 记录一个最终失败的 Trace batch。此失败专指 Trace 导出失败，不含 Metrics 管线自身的发送失败。
     */
    public void recordBatchFailure() {
        batches.add(1L, Attributes.of(RESULT, RESULT_FAILURE));
    }

    private void observeLastSuccess(ObservableDoubleMeasurement measurement) {
        Instant success = lastSuccess.get();
        if (success == null) {
            // 进程内尚无成功导出：不产生数据点，避免用 0 或 -1 冒充一次成功
            return;
        }
        measurement.record(success.getEpochSecond() + success.getNano() / (double) NANOS_PER_SECOND);
    }
}
