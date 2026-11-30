/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

/**
 * {@link ExporterTelemetry} 的指标口径测试：batch Counter 的 result 维度、最近成功 Gauge 的
 * epoch 秒与「未成功不产生数据点」语义、低基数属性约束。
 */
class ExporterTelemetryTest {
    private static final Instant SUCCESS_TIME = Instant.ofEpochSecond(1_700_000_010L, 500_000_000L);

    private InMemoryMetricReader reader;
    private SdkMeterProvider meterProvider;
    private ExporterTelemetry telemetry;

    @BeforeEach
    void setUp() {
        reader = InMemoryMetricReader.create();
        meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        telemetry = ExporterTelemetry.create(meterProvider);
    }

    @AfterEach
    void tearDown() {
        meterProvider.close();
    }

    @Test
    void batches_separatesSuccessAndFailureByResultAttribute() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);
        telemetry.recordBatchSuccess(SUCCESS_TIME.plusSeconds(1));
        telemetry.recordBatchFailure();

        assertThat(batchCount("success")).isEqualTo(2L);
        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(batchesMetric().getUnit()).isEqualTo("{batch}");
    }

    @Test
    void batches_useOnlyLowCardinalityResultAttribute() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);

        List<LongPointData> points = batchesMetric().getLongSumData().getPoints().stream()
                .collect(Collectors.toList());
        assertThat(points).hasSize(1);
        assertThat(points.get(0).getAttributes().asMap().keySet())
                .containsExactly(ExporterTelemetry.RESULT);
        assertThat(points.get(0).getAttributes().asMap().keySet())
                .doesNotContain(
                        AttributeKey.stringKey("trace_id"),
                        AttributeKey.stringKey("span_id"),
                        AttributeKey.stringKey("task_id"),
                        AttributeKey.stringKey("error.message"),
                        AttributeKey.stringKey("server.address"));
    }

    @Test
    void lastSuccess_isAbsentBeforeAnySuccess() {
        telemetry.recordBatchFailure();

        assertThat(lastSuccessMetric()).isNull();
        // 即便已存在 batch 计数，Gauge 仍不产生数据点
        assertThat(batchCount("failure")).isEqualTo(1L);
    }

    @Test
    void lastSuccess_reportsUnixEpochSeconds() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);

        List<DoublePointData> points = lastSuccessMetric().getDoubleGaugeData().getPoints().stream()
                .collect(Collectors.toList());
        assertThat(points).hasSize(1);
        assertThat(points.get(0).getValue()).isEqualTo(1_700_000_010.5d);
        assertThat(lastSuccessMetric().getUnit()).isEqualTo("s");
    }

    @Test
    void lastSuccess_advancesOnLaterSuccessAndIgnoresFailure() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);
        telemetry.recordBatchFailure();

        assertThat(lastSuccessEpochSeconds()).isEqualTo(1_700_000_010.5d);

        telemetry.recordBatchSuccess(SUCCESS_TIME.plusSeconds(30));
        assertThat(lastSuccessEpochSeconds()).isEqualTo(1_700_000_040.5d);
    }

    @Test
    void batches_areCumulativeAcrossCollections() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);
        assertThat(batchCount("success")).isEqualTo(1L);

        telemetry.recordBatchSuccess(SUCCESS_TIME.plusSeconds(1));
        telemetry.recordBatchFailure();

        // cumulative：后续采集报告进程内累计值而非增量，Collector 断连恢复后仍能收到当前累计快照
        assertThat(batchCount("success")).isEqualTo(2L);
        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(reader.getAggregationTemporality(InstrumentType.COUNTER))
                .isEqualTo(AggregationTemporality.CUMULATIVE);
    }

    @Test
    void processRestart_startsCountersFromZero() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);
        assertThat(batchCount("success")).isEqualTo(1L);

        // 新进程以全新 Provider 启动：不持久化、不从 Redis 恢复，Counter 从零累计
        InMemoryMetricReader restartedReader = InMemoryMetricReader.create();
        SdkMeterProvider restartedProvider = SdkMeterProvider.builder()
                .registerMetricReader(restartedReader)
                .build();
        try {
            ExporterTelemetry restarted = ExporterTelemetry.create(restartedProvider);
            assertThat(metricIn(restartedReader, ExporterTelemetry.BATCHES_METRIC)).isNull();
            assertThat(metricIn(restartedReader, ExporterTelemetry.LAST_SUCCESS_METRIC)).isNull();

            restarted.recordBatchFailure();
            assertThat(countIn(restartedReader, "failure")).isEqualTo(1L);
        } finally {
            restartedProvider.close();
        }
    }

    @Test
    void instruments_shareTheExporterInstrumentationScope() {
        telemetry.recordBatchSuccess(SUCCESS_TIME);

        assertThat(batchesMetric().getInstrumentationScopeInfo().getName())
                .isEqualTo(ExporterTelemetry.INSTRUMENTATION_SCOPE);
        assertThat(lastSuccessMetric().getInstrumentationScopeInfo().getName())
                .isEqualTo(ExporterTelemetry.INSTRUMENTATION_SCOPE);
    }

    private double lastSuccessEpochSeconds() {
        return lastSuccessMetric().getDoubleGaugeData().getPoints().iterator().next().getValue();
    }

    private long batchCount(String result) {
        return countIn(reader, result);
    }

    private MetricData batchesMetric() {
        return metric(ExporterTelemetry.BATCHES_METRIC);
    }

    private MetricData lastSuccessMetric() {
        return metric(ExporterTelemetry.LAST_SUCCESS_METRIC);
    }

    private MetricData metric(String name) {
        return metricIn(reader, name);
    }

    private static MetricData metricIn(InMemoryMetricReader source, String name) {
        return source.collectAllMetrics().stream()
                .filter(data -> name.equals(data.getName()))
                .findFirst()
                .orElse(null);
    }

    private static long countIn(InMemoryMetricReader source, String result) {
        MetricData metric = metricIn(source, ExporterTelemetry.BATCHES_METRIC);
        if (metric == null) {
            return 0L;
        }
        return metric.getLongSumData().getPoints().stream()
                .filter(point -> result.equals(point.getAttributes().get(ExporterTelemetry.RESULT)))
                .mapToLong(LongPointData::getValue)
                .findFirst()
                .orElse(0L);
    }
}
