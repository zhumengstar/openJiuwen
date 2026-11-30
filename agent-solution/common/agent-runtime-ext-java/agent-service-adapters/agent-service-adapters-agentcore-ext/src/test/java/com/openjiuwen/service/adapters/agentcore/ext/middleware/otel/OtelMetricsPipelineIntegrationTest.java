/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 导出可靠性 Metrics 管线的端到端装配测试：Trace/Metrics 同 Resource 身份、成功 batch 与 SDK span
 * 自观测同源上报、Metrics 出口故障隔离、双 Provider 的关闭顺序。
 */
class OtelMetricsPipelineIntegrationTest {
    private static final String SPAN_PROCESSED = "otel.sdk.processor.span.processed";
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
    private static final AttributeKey<String> INSTANCE_ID = AttributeKey.stringKey("service.instance.id");
    private static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");
    private static final AttributeKey<String> SERVICE_VERSION = AttributeKey.stringKey("service.version");
    private static final AttributeKey<String> RESULT = AttributeKey.stringKey("result");
    private static final Supplier<TraceContextCarrier> NO_CARRIER = () -> null;

    private OtelTracerConfig config() {
        return OtelTracerConfig.builder()
                .exporterType("otlp")
                .exporterEndpoint("http://localhost:4317")
                .protocol("grpc")
                .serviceName("edp-agent")
                .serviceVersion("0.1.16")
                .isRedactionEnabled(false)
                .maxAttrLength(-1)
                .build();
    }

    private SdkMeterProvider meterProviderWith(Resource resource, InMemoryMetricReader reader) {
        return SdkMeterProvider.builder().setResource(resource).registerMetricReader(reader).build();
    }

    @Test
    void traceAndMetrics_carryTheSameResourceIdentity() {
        Resource resource = OtelSdkFactory.createResource(config(), "runtime-pod-1");
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider meterProvider = meterProviderWith(resource, reader);
        ExporterTelemetry telemetry = ExporterTelemetry.create(meterProvider);
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = OtelSdkFactory.createProvider(config(), resource, spanExporter,
                NO_CARRIER, new OtelSdkFactory.MetricsWiring(meterProvider, telemetry));

        tracerProvider.get("test").spanBuilder("probe").startSpan().end();
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);
        telemetry.recordBatchSuccess(Instant.now());

        Resource spanResource = spanExporter.getFinishedSpanItems().get(0).getResource();
        Resource metricResource = reader.collectAllMetrics().iterator().next().getResource();
        assertThat(spanResource.getAttribute(INSTANCE_ID)).isEqualTo("runtime-pod-1");
        // Metrics 与 Trace 必须携带同一组 service 身份，后端按 service.instance.id 识别 runtime 实例
        assertThat(metricResource.getAttribute(INSTANCE_ID)).isEqualTo("runtime-pod-1");
        assertThat(metricResource.getAttribute(SERVICE_NAME)).isEqualTo("edp-agent");
        assertThat(metricResource.getAttribute(SERVICE_VERSION)).isEqualTo("0.1.16");

        tracerProvider.close();
        meterProvider.close();
    }

    @Test
    void successfulBatches_feedBothTheCustomCounterAndTheSdkSpanCounter() {
        Resource resource = OtelSdkFactory.createResource(config(), "runtime-pod-2");
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider meterProvider = meterProviderWith(resource, reader);
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = OtelSdkFactory.createProvider(config(), resource, spanExporter,
                NO_CARRIER, OtelSdkFactory.MetricsWiring.of(meterProvider));

        Tracer tracer = tracerProvider.get("test");
        for (int index = 0; index < 3; index++) {
            tracer.spanBuilder("probe-" + index).startSpan().end();
        }
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        // 自定义 batch Counter：按 batch 终态累计
        assertThat(customBatchCount(reader, "success")).isEqualTo(1L);
        assertThat(customBatchCount(reader, "failure")).isZero();
        // SDK 自观测：同一 provider 上的 span processed 按 span 数记录且无 error.type
        MetricData processed = named(reader, SPAN_PROCESSED);
        assertThat(processed).isNotNull();
        assertThat(processed.getLongSumData().getPoints().stream()
                .filter(point -> point.getAttributes().get(ERROR_TYPE) == null)
                .mapToLong(LongPointData::getValue)
                .sum()).isEqualTo(3L);
        assertThat(spanExporter.getFinishedSpanItems()).hasSize(3);

        tracerProvider.close();
        meterProvider.close();
    }

    @Test
    void metricsExporterFailure_isConfinedToTheMetricsPipeline() throws Exception {
        Resource resource = OtelSdkFactory.createResource(config(), "runtime-pod-3");
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        // 真实周期 Reader + 每周期都失败的 Metrics exporter，同时挂一个内存 Reader 以便读取统计
        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .setResource(resource)
                .registerMetricReader(PeriodicMetricReader
                        .builder(new ExplodingExporter())
                        .setInterval(Duration.ofMillis(30))
                        .build())
                .registerMetricReader(reader)
                .build();
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = OtelSdkFactory.createProvider(config(), resource, spanExporter,
                NO_CARRIER, OtelSdkFactory.MetricsWiring.of(meterProvider));
        Tracer tracer = tracerProvider.get("test");

        tracer.spanBuilder("before-metrics-failure").startSpan().end();
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);
        // 让多个 Metrics 导出周期都以失败结束
        Thread.sleep(200L);

        assertThatCode(() -> tracer.spanBuilder("after-metrics-failure").startSpan().end())
                .doesNotThrowAnyException();
        tracerProvider.forceFlush().join(10, TimeUnit.SECONDS);

        assertThat(spanExporter.getFinishedSpanItems()).extracting(SpanData::getName)
                .containsExactlyInAnyOrder("before-metrics-failure", "after-metrics-failure");
        // Metrics 出口故障不得被计入 Trace 导出 failure
        assertThat(customBatchCount(reader, "success")).isEqualTo(2L);
        assertThat(customBatchCount(reader, "failure")).isZero();

        new OtelAutoConfiguration.OtelProviderHolder(tracerProvider, meterProvider).close();
    }

    @Test
    void providerHolder_closesTraceBeforeClosingMetrics() {
        List<String> shutdownOrder = new CopyOnWriteArrayList<>();
        SpanExporter spanExporter = new OrderRecordingSpanExporter(shutdownOrder);
        Resource resource = OtelSdkFactory.createResource(config(), "runtime-pod-4");
        MetricExporter metricExporter = new OrderRecordingMetricExporter(shutdownOrder);
        SdkMeterProvider meterProvider = OtelSdkFactory.createMeterProvider(resource, metricExporter,
                Duration.ofHours(1));
        ExporterTelemetry telemetry = ExporterTelemetry.create(meterProvider);
        SdkTracerProvider tracerProvider = OtelSdkFactory.createProvider(config(), resource, spanExporter,
                NO_CARRIER, new OtelSdkFactory.MetricsWiring(meterProvider, telemetry));

        new OtelAutoConfiguration.OtelProviderHolder(tracerProvider, meterProvider).close();

        // 先 Trace 后 Metrics：最后的 Trace batch 必须先落定计数，再 flush 指标
        assertThat(shutdownOrder).containsExactly("trace", "metrics");
    }

    @Test
    void metricExporter_usesCumulativeTemporalityForBothProtocols() {
        MetricExporter grpc = OtelMetricsExporterFactory.createMetricExporter(envProperties("grpc"));
        MetricExporter http = OtelMetricsExporterFactory.createMetricExporter(envProperties("http"));

        assertThat(grpc.getAggregationTemporality(InstrumentType.COUNTER))
                .isEqualTo(AggregationTemporality.CUMULATIVE);
        assertThat(grpc.getAggregationTemporality(InstrumentType.OBSERVABLE_GAUGE))
                .isEqualTo(AggregationTemporality.CUMULATIVE);
        assertThat(http.getAggregationTemporality(InstrumentType.COUNTER))
                .isEqualTo(AggregationTemporality.CUMULATIVE);

        grpc.close();
        http.close();
    }

    @Test
    void factoryBuiltMeterProvider_isUsableForBothProtocols() {
        Resource resource = OtelSdkFactory.createResource(config(), "runtime-pod-5");

        SdkMeterProvider grpc = OtelSdkFactory.createMeterProvider(resource, envProperties("grpc"));
        SdkMeterProvider http = OtelSdkFactory.createMeterProvider(resource, envProperties("http"));

        assertThat(grpc.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(http.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
        grpc.close();
        http.close();
    }

    private OtelEnvProperties envProperties(String protocol) {
        Map<String, String> env = Map.of(
                "OTEL_EXPORTER_OTLP_PROTOCOL", protocol,
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        // 周期取 1 小时：本用例只验证装配，不触发真实网络导出
        Map<String, String> overrides = Map.of("metric-export-interval", "3600000");
        return new OtelEnvProperties(env::get, overrides::get, null);
    }

    private static long customBatchCount(InMemoryMetricReader reader, String result) {
        MetricData metric = named(reader, ExporterTelemetry.BATCHES_METRIC);
        if (metric == null) {
            return 0L;
        }
        return metric.getLongSumData().getPoints().stream()
                .filter(point -> result.equals(point.getAttributes().get(RESULT)))
                .mapToLong(LongPointData::getValue)
                .findFirst()
                .orElse(0L);
    }

    private static MetricData named(InMemoryMetricReader reader, String name) {
        return reader.collectAllMetrics().stream()
                .filter(data -> name.equals(data.getName()))
                .findFirst()
                .orElse(null);
    }

    private static final class OrderRecordingSpanExporter implements SpanExporter {
        private final List<String> order;

        private OrderRecordingSpanExporter(List<String> order) {
            this.order = order;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return CompletableResultCode.ofSuccess();
        }

        // shutdown 先于 flush 声明，与下列 OrderRecordingMetricExporter 保持同序
        @Override
        public CompletableResultCode shutdown() {
            order.add("trace");
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }
    }

    private static final class OrderRecordingMetricExporter implements MetricExporter {
        private final List<String> order;
        private final AtomicInteger shutdownCalls = new AtomicInteger();

        private OrderRecordingMetricExporter(List<String> order) {
            this.order = order;
        }

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            if (shutdownCalls.compareAndSet(0, 1)) {
                order.add("metrics");
            }
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }

        @Override
        public void close() {
            shutdown();
        }

        // flush 置于类末，避免与 shutdown 尾部形成连续同形段
        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }
    }

    /** 每次导出都抛异常的 Metrics exporter，用于验证出口故障隔离。 */
    private static final class ExplodingExporter implements MetricExporter {
        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            throw new IllegalStateException("metrics collector unreachable");
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }
    }
}
