/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.InternalTelemetryVersion;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessorBuilder;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * SDK 1.64.0 真实 BatchSpanProcessor 自观测指标的契约测试：指标名、单位、组件属性与 error.type 口径，
 * 并用小队列真实压满验证 {@code queue_full} 丢弃按 span 数记录（不反射读取 SDK 私有队列）。
 */
class OtelSdkProcessorMetricsTest {
    private static final String SPAN_PROCESSED = "otel.sdk.processor.span.processed";
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
    private static final AttributeKey<String> COMPONENT_TYPE = AttributeKey.stringKey("otel.component.type");
    private static final AttributeKey<String> COMPONENT_NAME = AttributeKey.stringKey("otel.component.name");

    private static final String ERROR_QUEUE_FULL = "queue_full";
    private static final String ERROR_EXPORT_FAILED = "export_failed";

    private InMemoryMetricReader reader;
    private SdkMeterProvider meterProvider;
    private SdkTracerProvider tracerProvider;

    @BeforeEach
    void setUp() {
        reader = InMemoryMetricReader.create();
        meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
    }

    @AfterEach
    void tearDown() {
        if (tracerProvider != null) {
            tracerProvider.close();
        }
        meterProvider.close();
    }

    @Test
    void selfObservation_isAbsentWhenNoMeterProviderIsConfigured() {
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(InMemorySpanExporter.create()).build())
                .build();
        tracerProvider.get("test").spanBuilder("probe").startSpan().end();
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        assertThat(metric(SPAN_PROCESSED)).isNull();
    }

    @Test
    void exportedSpans_areCountedPerSpanWithoutErrorType() {
        Tracer tracer = providerWith(InMemorySpanExporter.create(), 512, 8);
        emitSpans(tracer, "probe-", 5);
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        MetricData processed = metric(SPAN_PROCESSED);
        assertThat(processed).isNotNull();
        assertThat(processed.getUnit()).isEqualTo("span");
        assertThat(value(processed, point -> point.getAttributes().get(ERROR_TYPE) == null)).isEqualTo(5L);
        assertThat(componentTypeOf(processed)).isEqualTo("batching_span_processor");
        assertThat(componentNameOf(processed)).startsWith("batching_span_processor/");
        assertThat(processed.getInstrumentationScopeInfo().getName()).isEqualTo("io.opentelemetry.sdk.trace");
    }

    @Test
    void failedExports_areCountedWithTheNonQueueFullErrorType() {
        Tracer tracer = providerWith(new FailingExporter(), 512, 8);
        emitSpans(tracer, "probe-", 3);
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        MetricData processed = metric(SPAN_PROCESSED);
        assertThat(processed).isNotNull();
        assertThat(value(processed, errorTypeIs(ERROR_EXPORT_FAILED))).isEqualTo(3L);
        // 导出失败的 span 不使用 queue_full 口径，客户据此与队列满丢弃区分
        assertThat(value(processed, errorTypeIs(ERROR_QUEUE_FULL))).isZero();
        assertThat(componentTypeOf(processed)).isEqualTo("batching_span_processor");
    }

    @Test
    void queueFullDrops_areCountedPerSpanWithQueueFullErrorType() {
        BlockingExporter blocking = new BlockingExporter();
        Tracer tracer = providerWith(blocking, 8, 1);

        // 有界队列压满：worker 阻塞在首个 batch，其余 span 入队失败被丢弃
        emitSpans(tracer, "flood-", 200);
        blocking.release();
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        MetricData processed = metric(SPAN_PROCESSED);
        assertThat(processed).isNotNull();
        long dropped = value(processed, errorTypeIs(ERROR_QUEUE_FULL));
        long exported = value(processed, point -> point.getAttributes().get(ERROR_TYPE) == null);
        assertThat(dropped).isPositive();
        assertThat(exported).isPositive();
        // 成功与丢弃按 span 单位共同覆盖投放量，证明二者口径一致、不重不漏
        assertThat(exported + dropped).isEqualTo(200L);
        assertThat(componentTypeOf(processed)).isEqualTo("batching_span_processor");
        assertThat(componentNameOf(processed)).startsWith("batching_span_processor/");
    }

    /**
     * 装配挂上给定 exporter 的 BatchSpanProcessor：队列容量与批大小由用例指定，导出周期拉长到 1 小时，
     * 使计数只由 forceFlush 驱动，并打开 LATEST 口径的 SDK 自观测指标。
     *
     * @param exporter 被计数的下游 exporter 替身
     * @param maxQueueSize 有界队列容量，用于压满队列复现 queue_full 丢弃
     * @param maxExportBatchSize 单批最大 span 数
     * @return 已挂载 meter provider 与自观测口径的处理器
     */
    private BatchSpanProcessor newProcessor(SpanExporter exporter, int maxQueueSize, int maxExportBatchSize) {
        BatchSpanProcessorBuilder builder = BatchSpanProcessor.builder(exporter);
        builder.setMaxQueueSize(maxQueueSize);
        builder.setMaxExportBatchSize(maxExportBatchSize);
        builder.setScheduleDelay(Duration.ofHours(1));
        builder.setMeterProvider(meterProvider);
        builder.setInternalTelemetryVersion(InternalTelemetryVersion.LATEST);
        return builder.build();
    }

    /**
     * 用 {@link #newProcessor} 装好 TracerProvider 并返回发 span 的入口。
     *
     * @param exporter 被计数的下游 exporter 替身
     * @param maxQueueSize 有界队列容量
     * @param maxExportBatchSize 单批最大 span 数
     * @return 该 provider 下名为 test 的 Tracer
     */
    private Tracer providerWith(SpanExporter exporter, int maxQueueSize, int maxExportBatchSize) {
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(newProcessor(exporter, maxQueueSize, maxExportBatchSize))
                .build();
        return tracerProvider.get("test");
    }

    /**
     * 投放若干 span，用于驱动 processor 的自观测计数。
     *
     * @param tracer 发 span 的入口
     * @param prefix span 名前缀，末尾自带分隔符
     * @param count 投放个数
     */
    private void emitSpans(Tracer tracer, String prefix, int count) {
        for (int index = 0; index < count; index++) {
            tracer.spanBuilder(prefix + index).startSpan().end();
        }
    }

    private static Predicate<LongPointData> errorTypeIs(String errorType) {
        return point -> errorType.equals(point.getAttributes().get(ERROR_TYPE));
    }

    private static long value(MetricData metric, Predicate<LongPointData> selector) {
        return metric.getLongSumData().getPoints().stream()
                .filter(selector)
                .mapToLong(LongPointData::getValue)
                .findFirst()
                .orElse(0L);
    }

    private static String componentTypeOf(MetricData metric) {
        return firstAttribute(metric, COMPONENT_TYPE);
    }

    private static String componentNameOf(MetricData metric) {
        return firstAttribute(metric, COMPONENT_NAME);
    }

    private static String firstAttribute(MetricData metric, AttributeKey<String> key) {
        return metric.getLongSumData().getPoints().stream()
                .map(point -> point.getAttributes().get(key))
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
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

    private static final class FailingExporter implements SpanExporter {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return CompletableResultCode.ofFailure();
        }

        // shutdown 先于 flush 声明，与下列 BlockingExporter 保持同序
        @Override
        public CompletableResultCode shutdown() {
            return success();
        }

        @Override
        public CompletableResultCode flush() {
            return success();
        }
    }

    /** 阻塞在首次导出上的 exporter，用于把有界队列压满。 */
    private static final class BlockingExporter implements SpanExporter {
        private final CountDownLatch gate = new CountDownLatch(1);

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            try {
                gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // 中断按导出失败上报：本替身不在业务线程上协作中断，故不恢复中断标志
                return CompletableResultCode.ofFailure();
            }
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            return success();
        }

        @Override
        public CompletableResultCode flush() {
            return success();
        }

        void release() {
            gate.countDown();
        }
    }
}
