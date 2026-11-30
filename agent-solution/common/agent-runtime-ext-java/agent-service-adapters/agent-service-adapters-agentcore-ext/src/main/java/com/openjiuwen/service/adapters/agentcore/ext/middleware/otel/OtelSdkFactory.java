/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.InternalTelemetryVersion;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;

/**
 * Builds the {@link SdkTracerProvider} used by the trajectory pipeline. The provider is
 * self-built (instead of reusing {@code OtelTracerSetup}) so the Resource can carry
 * {@code service.instance.id}, which the extension's setup does not support.
 *
 * <p>同时负责创建与 Trace 共用 Resource 身份的 {@link SdkMeterProvider}：其 PeriodicMetricReader
 * 承载自定义的导出可靠性指标，并通过 {@code BatchSpanProcessor.setMeterProvider} 接入 SDK 内部的
 * span processor 自观测（queue_full 丢弃、导出失败、成功 span 数）。</p>
 *
 * @since 2026-08-07
 */
public final class OtelSdkFactory {
    /** Resource 中的 {@code service.instance.id} 键，Trace 与 Metrics 必须取同一值。 */
    static final AttributeKey<String> SERVICE_INSTANCE_ID = AttributeKey.stringKey("service.instance.id");
    static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");
    static final AttributeKey<String> SERVICE_VERSION = AttributeKey.stringKey("service.version");

    private OtelSdkFactory() {
    }

    /**
     * Creates a provider wired as: SessionIdSpanProcessor → TurnIndexSpanProcessor →
     * TaskIdSpanProcessor → SandboxIdSpanProcessor → ErrorMessageSpanProcessor →
     * AgentInstanceIdSpanProcessor → BatchSpanProcessor → OtelCompatSpanExporter → the given exporter.
     *
     * @param config     tracer configuration (from {@link OtelEnvProperties#toTracerConfig()})
     * @param exporter   downstream exporter (OTLP in production, in-memory for tests)
     * @param instanceId value for {@code service.instance.id}; a random UUID is used when null/blank
     * @return configured provider; caller owns shutdown (forceFlush then close)
     */
    public static SdkTracerProvider createProvider(OtelTracerConfig config, SpanExporter exporter,
                                                   String instanceId) {
        return createProvider(config, exporter, instanceId, () -> null);
    }

    /**
     * Creates a provider additionally wiring {@link TurnIndexSpanProcessor}（cascade.turn_index）
     * with a lazy carrier supplier.
     *
     * @param config          tracer configuration
     * @param exporter        downstream exporter
     * @param instanceId      service.instance.id value
     * @param carrierSupplier lazy trace-context-carrier supplier (turn index source)
     * @return configured provider; caller owns shutdown
     */
    public static SdkTracerProvider createProvider(OtelTracerConfig config, SpanExporter exporter,
                                                   String instanceId,
                                                   Supplier<TraceContextCarrier> carrierSupplier) {
        return createProvider(config, createResource(config, instanceId), exporter, carrierSupplier,
                MetricsWiring.disabled());
    }

    /**
     * Creates a provider with the full export-reliability wiring: the trace batch pipeline counts
     * its terminal results into {@code telemetry}, and {@code meterProvider} enables the SDK's
     * BatchSpanProcessor self-observation (queue_full drops / export failures / exported spans).
     *
     * @param config          tracer configuration
     * @param resource        shared Resource (must be the one used by the meter provider)
     * @param exporter        downstream exporter (OTLP in production, in-memory for tests)
     * @param carrierSupplier lazy trace-context-carrier supplier (turn index and task id source)
     * @param metrics         metrics-side wiring, or {@link MetricsWiring#disabled()} to disable both
     *                        the SDK metrics and the counting wrapper
     * @return configured provider; caller owns shutdown
     */
    public static SdkTracerProvider createProvider(OtelTracerConfig config, Resource resource,
                                                   SpanExporter exporter,
                                                   Supplier<TraceContextCarrier> carrierSupplier,
                                                   MetricsWiring metrics) {
        SdkMeterProvider meterProvider = metrics.meterProvider();
        SpanExporter compatExporter = new OtelCompatSpanExporter(exporter);
        SpanExporter pipelineExporter = meterProvider == null
                ? compatExporter
                : new CountingSpanExporter(compatExporter, metrics.telemetry(),
                        Duration.ofMillis(config.getExportTimeoutMs()));

        var batchBuilder = BatchSpanProcessor.builder(pipelineExporter)
                .setScheduleDelay(config.getScheduleDelayMillis(), TimeUnit.MILLISECONDS)
                .setMaxExportBatchSize(config.getMaxExportBatchSize())
                .setExporterTimeout(config.getExportTimeoutMs(), TimeUnit.MILLISECONDS);
        if (meterProvider != null) {
            // SEMCONV 口径的 SDK 自观测（otel.sdk.processor.span.processed）。
            // 1.64.0 的枚举常量为 LATEST；设计文档中的 "SEMCONV" 即指该版本。
            batchBuilder.setMeterProvider(meterProvider)
                    .setInternalTelemetryVersion(InternalTelemetryVersion.LATEST);
        }

        return SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(config.getSampleRate())))
                .addSpanProcessor(new SessionIdSpanProcessor())
                .addSpanProcessor(new TurnIndexSpanProcessor(carrierSupplier))
                .addSpanProcessor(new TaskIdSpanProcessor(carrierSupplier))
                .addSpanProcessor(new SandboxIdSpanProcessor())
                .addSpanProcessor(new ErrorMessageSpanProcessor())
                .addSpanProcessor(new AgentInstanceIdSpanProcessor())
                .addSpanProcessor(batchBuilder.build())
                .build();
    }

    /**
     * Builds the Resource shared by the Trace and Metrics pipelines.
     *
     * @param config     tracer configuration
     * @param instanceId value for {@code service.instance.id}; a random UUID is used when null/blank
     * @return Resource carrying service.name / service.version / service.instance.id
     */
    public static Resource createResource(OtelTracerConfig config, String instanceId) {
        String resolvedInstanceId = instanceId == null || instanceId.isBlank()
                ? UUID.randomUUID().toString() : instanceId;
        return Resource.getDefault().merge(Resource.create(Attributes.of(
                SERVICE_NAME, config.getServiceName(),
                SERVICE_VERSION, config.getServiceVersion() != null ? config.getServiceVersion() : "unknown",
                SERVICE_INSTANCE_ID, resolvedInstanceId)));
    }

    /**
     * Creates the meter provider that carries both the custom export-reliability instruments and the
     * SDK's BatchSpanProcessor self-observation, exporting on a fixed interval.
     *
     * @param resource  Resource shared with the Trace pipeline
     * @param exporter  metrics exporter (must be a Metrics-signal exporter, never the trace one)
     * @param interval  periodic push interval
     * @return configured meter provider; caller owns shutdown (forceFlush then close)
     */
    public static SdkMeterProvider createMeterProvider(Resource resource, MetricExporter exporter,
                                                       Duration interval) {
        return SdkMeterProvider.builder()
                .setResource(resource)
                .registerMetricReader(PeriodicMetricReader.builder(exporter)
                        .setInterval(interval)
                        .build())
                .build();
    }

    /**
     * Creates the meter provider bound to the configured OTLP Collector.
     *
     * @param resource   Resource shared with the Trace pipeline
     * @param properties resolved OTel connection and metric-cycle configuration
     * @return configured meter provider; caller owns shutdown
     */
    public static SdkMeterProvider createMeterProvider(Resource resource, OtelEnvProperties properties) {
        return createMeterProvider(resource, OtelMetricsExporterFactory.createMetricExporter(properties),
                properties.getMetricExportInterval());
    }

    /**
     * Metrics 侧的两个装配件：{@code meterProvider} 承载 SDK 自观测与自定义指标，{@code telemetry}
     * 承接 batch 终态统计。二者同生同灭——没有 MeterProvider 就没有指标出口，也就无处计量 batch。
     *
     * @param meterProvider 与 Trace 共用 Resource 的 MeterProvider；关闭 Metrics 出口时为 null
     * @param telemetry     batch 终态遥测句柄；关闭 Metrics 出口时为 null
     * @since 0.1.14
     */
    public record MetricsWiring(SdkMeterProvider meterProvider, ExporterTelemetry telemetry) {
        /**
         * 在给定 MeterProvider 上装配导出可靠性遥测。
         *
         * @param meterProvider 与 Trace 共用 Resource 的 MeterProvider
         * @return 已完成 instruments 注册的装配件
         */
        public static MetricsWiring of(SdkMeterProvider meterProvider) {
            return new MetricsWiring(meterProvider, ExporterTelemetry.create(meterProvider));
        }

        /**
         * 关闭 Metrics 出口时的装配件：Trace 管线退化为不带计数包装的纯净链路。
         *
         * @return 两项皆空的装配件
         */
        public static MetricsWiring disabled() {
            return new MetricsWiring(null, null);
        }
    }
}
