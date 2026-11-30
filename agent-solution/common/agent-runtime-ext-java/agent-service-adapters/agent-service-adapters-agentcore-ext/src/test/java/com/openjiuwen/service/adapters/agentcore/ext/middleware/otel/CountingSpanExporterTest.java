/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link CountingSpanExporter} 的 batch 终态计量测试：同步抛错/异步成功/异步失败的计量单位、
 * 超时与迟到回调竞争下的 exactly-once、flush/shutdown 委托语义。
 */
class CountingSpanExporterTest {
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(50);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(5);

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
    void export_delegatesAndCountsOneSuccessBatch() {
        RecordingExporter delegate = new RecordingExporter();
        CountingSpanExporter exporter = new CountingSpanExporter(delegate, telemetry, LONG_TIMEOUT);

        CompletableResultCode result = exporter.export(List.of());

        assertThat(result.isSuccess()).isTrue();
        assertThat(delegate.exportCalls.get()).isEqualTo(1);
        assertThat(batchCount("success")).isEqualTo(1L);
        assertThat(batchCount("failure")).isZero();
        assertThat(lastSuccessGaugeValue()).isPresent();
        exporter.shutdown();
    }

    @Test
    void export_countsOneFailureBatchWhenDownstreamFails() {
        RecordingExporter delegate = new RecordingExporter();
        delegate.failExports = true;
        CountingSpanExporter exporter = new CountingSpanExporter(delegate, telemetry, LONG_TIMEOUT);

        CompletableResultCode result = exporter.export(List.of());

        assertThat(result.isSuccess()).isFalse();
        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(batchCount("success")).isZero();
        assertThat(lastSuccessGaugeValue()).isEmpty();
        exporter.shutdown();
    }

    @Test
    void export_countsFailureWhenDownstreamThrowsSynchronously() {
        SpanExporter throwing = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                throw new IllegalStateException("downstream blew up");
            }

            @Override
            public CompletableResultCode shutdown() {
                return success();
            }

            @Override
            public CompletableResultCode flush() {
                return success();
            }
        };
        CountingSpanExporter exporter = new CountingSpanExporter(throwing, telemetry, LONG_TIMEOUT);

        assertThatThrownBy(() -> exporter.export(List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("downstream blew up");

        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(batchCount("success")).isZero();
        exporter.shutdown();
    }

    @Test
    void export_timesOutAndLateSuccessDoesNotFlipTheBatch() {
        RecordingExporter delegate = new RecordingExporter();
        delegate.deferCompletion = true;
        CountingSpanExporter exporter = new CountingSpanExporter(delegate, telemetry, SHORT_TIMEOUT);

        CompletableResultCode result = exporter.export(List.of());
        result.join(5, TimeUnit.SECONDS);

        // 超时按失败终结，SDK 侧 join 边界与 batch Counter 口径一致
        assertThat(result.isDone()).isTrue();
        assertThat(result.isSuccess()).isFalse();
        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(lastSuccessGaugeValue()).isEmpty();

        // 迟到的成功回调不得把已终结失败的 batch 改记成功，也不得更新最近成功时刻
        delegate.completeSuccessfully();
        assertThat(result.isDone()).isTrue();
        assertThat(result.isSuccess()).isFalse();
        assertThat(batchCount("failure")).isEqualTo(1L);
        assertThat(batchCount("success")).isZero();
        assertThat(lastSuccessGaugeValue()).isEmpty();
        exporter.shutdown();
    }

    @Test
    void export_countsEachBatchExactlyOnce() {
        RecordingExporter delegate = new RecordingExporter();
        CountingSpanExporter exporter = new CountingSpanExporter(delegate, telemetry, LONG_TIMEOUT);

        for (int index = 0; index < 4; index++) {
            exporter.export(List.of()).join(5, TimeUnit.SECONDS);
        }

        assertThat(batchCount("success")).isEqualTo(4L);
        assertThat(delegate.exportCalls.get()).isEqualTo(4);
        exporter.shutdown();
    }

    @Test
    void flushAndShutdown_areDelegated() {
        RecordingExporter delegate = new RecordingExporter();
        CountingSpanExporter exporter = new CountingSpanExporter(delegate, telemetry, LONG_TIMEOUT);

        assertThat(exporter.flush().isSuccess()).isTrue();
        assertThat(exporter.shutdown().isSuccess()).isTrue();
        assertThat(delegate.flushCalls.get()).isEqualTo(1);
        assertThat(delegate.shutdownCalls.get()).isEqualTo(1);
    }

    private OptionalDouble lastSuccessGaugeValue() {
        MetricData metric = metric(ExporterTelemetry.LAST_SUCCESS_METRIC);
        if (metric == null) {
            return OptionalDouble.empty();
        }
        return metric.getDoubleGaugeData().getPoints().stream()
                .mapToDouble(DoublePointData::getValue)
                .findFirst();
    }

    private long batchCount(String result) {
        MetricData metric = metric(ExporterTelemetry.BATCHES_METRIC);
        if (metric == null) {
            return 0L;
        }
        return metric.getLongSumData().getPoints().stream()
                .filter(point -> result.equals(point.getAttributes().get(ExporterTelemetry.RESULT)))
                .mapToLong(LongPointData::getValue)
                .findFirst()
                .orElse(0L);
    }

    private MetricData metric(String name) {
        return reader.collectAllMetrics().stream()
                .filter(data -> name.equals(data.getName()))
                .findFirst()
                .orElse(null);
    }

    /**
     * 替身 exporter 终态方法的统一返回值，避免各处重复构造 SDK 返回码。
     *
     * @return 已判定成功的返回码
     */
    private static CompletableResultCode success() {
        return CompletableResultCode.ofSuccess();
    }

    /** 可编程终态时间的下游 exporter 替身。 */
    private static final class RecordingExporter implements SpanExporter {
        private final AtomicInteger exportCalls = new AtomicInteger();
        private final AtomicInteger flushCalls = new AtomicInteger();
        private final AtomicInteger shutdownCalls = new AtomicInteger();
        private final CompletableResultCode deferred = new CompletableResultCode();

        private volatile boolean failExports;
        private volatile boolean deferCompletion;

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            exportCalls.incrementAndGet();
            if (deferCompletion) {
                return deferred;
            }
            return failExports ? CompletableResultCode.ofFailure() : CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            flushCalls.incrementAndGet();
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdownCalls.incrementAndGet();
            return success();
        }

        void completeSuccessfully() {
            deferred.succeed();
        }
    }
}
