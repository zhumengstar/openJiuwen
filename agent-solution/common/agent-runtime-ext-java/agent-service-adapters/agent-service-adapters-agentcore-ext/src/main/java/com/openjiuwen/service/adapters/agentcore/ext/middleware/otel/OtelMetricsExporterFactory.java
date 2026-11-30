/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporterBuilder;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporterBuilder;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.metrics.export.MetricExporter;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按既有 OTLP 连接配置构建 Metrics 专用 exporter。
 *
 * <p>Trace 与 Metrics 复用同一组 {@code OTEL_EXPORTER_OTLP_ENDPOINT/PROTOCOL/HEADERS} 与
 * {@code openjiuwen.service.otel} 连接配置，但使用各自的 exporter/reader 实例——不得把 Trace
 * exporter 复用为 Metric exporter。Metrics 超时优先取 Metrics 专用配置，未配置时沿用通用
 * {@code OTEL_EXPORTER_OTLP_TIMEOUT}。</p>
 *
 * <p>所有 Counter 使用 cumulative temporality；Metrics 管线自身不可达时由 OTLP exporter 按 SDK
 * 行为重试/记录诊断日志，不得递归生成「Metrics 导出失败」指标并经同一故障管线发送。</p>
 *
 * @since 2026-10-21
 */
public final class OtelMetricsExporterFactory {
    /** OTLP/HTTP 协议下 Metrics signal 的标准路径，与 Trace 的 {@code /v1/traces} 对应。 */
    static final String HTTP_METRICS_PATH = "/v1/metrics";

    private OtelMetricsExporterFactory() {
    }

    /**
     * 构建与 Trace 同 Collector、同 Resource 身份的 OTLP Metrics exporter。
     *
     * @param properties 已解析的 OTel 连接与周期配置
     * @return Metrics exporter；协议非法时由 {@link OtelEnvProperties#getProtocol()} 抛出
     */
    public static MetricExporter createMetricExporter(OtelEnvProperties properties) {
        String protocol = properties.getProtocol();
        String endpoint = properties.getEndpoint();
        Duration timeout = properties.getMetricExportTimeout();
        Map<String, String> headers = new LinkedHashMap<>(properties.getHeaders());

        if ("http".equals(protocol)) {
            OtlpHttpMetricExporterBuilder builder = OtlpHttpMetricExporter.builder()
                    .setAggregationTemporalitySelector(AggregationTemporalitySelector.alwaysCumulative())
                    .setTimeout(timeout);
            String httpEndpoint = withMetricsPath(endpoint);
            if (httpEndpoint != null && !httpEndpoint.isEmpty()) {
                builder.setEndpoint(httpEndpoint);
            }
            if (!headers.isEmpty()) {
                builder.setHeaders(() -> headers);
            }
            return builder.build();
        }

        // OtelEnvProperties#getProtocol 已限定取值，此处只会是 grpc
        OtlpGrpcMetricExporterBuilder builder = OtlpGrpcMetricExporter.builder()
                .setAggregationTemporalitySelector(AggregationTemporalitySelector.alwaysCumulative())
                .setTimeout(timeout);
        if (endpoint != null && !endpoint.isEmpty()) {
            builder.setEndpoint(endpoint);
        }
        if (!headers.isEmpty()) {
            builder.setHeaders(() -> headers);
        }
        return builder.build();
    }

    private static String withMetricsPath(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) {
            return endpoint;
        }
        return endpoint.endsWith(HTTP_METRICS_PATH) ? endpoint : endpoint + HTTP_METRICS_PATH;
    }
}
