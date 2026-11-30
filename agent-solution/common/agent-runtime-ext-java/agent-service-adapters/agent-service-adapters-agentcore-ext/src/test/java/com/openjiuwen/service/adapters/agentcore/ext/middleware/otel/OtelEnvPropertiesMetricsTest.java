/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Metrics 周期与超时的解析测试：项目配置 / 标准环境变量 / 默认值的优先级，以及非法值启动期失败。
 */
class OtelEnvPropertiesMetricsTest {
    private OtelEnvProperties from(Map<String, String> env) {
        return new OtelEnvProperties(env::get, null, null);
    }

    @Test
    void metricExportInterval_defaultIs60Seconds() {
        assertThat(from(Map.of()).getMetricExportInterval()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void metricExportInterval_readsStandardEnvVarAsMilliseconds() {
        OtelEnvProperties props = from(Map.of("OTEL_METRIC_EXPORT_INTERVAL", "15000"));

        assertThat(props.getMetricExportInterval()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void metricExportInterval_springOverrideWinsOverEnv() {
        Map<String, String> env = Map.of("OTEL_METRIC_EXPORT_INTERVAL", "15000");
        Map<String, String> overrides = Map.of("metric-export-interval", "45000");
        OtelEnvProperties props = new OtelEnvProperties(env::get, overrides::get, null);

        assertThat(props.getMetricExportInterval()).isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void metricExportInterval_springOverrideAcceptsIsoDuration() {
        Map<String, String> overrides = Map.of("metric-export-interval", "90s");
        OtelEnvProperties props = new OtelEnvProperties(key -> null, overrides::get, null);

        assertThat(props.getMetricExportInterval()).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void metricExportInterval_illegalValueFailsFast() {
        assertThatThrownBy(() -> from(Map.of("OTEL_METRIC_EXPORT_INTERVAL", "sixty")).getMetricExportInterval())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OTEL_METRIC_EXPORT_INTERVAL");
    }

    @Test
    void metricExportInterval_zeroOrNegativeFailsFast() {
        assertThatThrownBy(() -> from(Map.of("OTEL_METRIC_EXPORT_INTERVAL", "0")).getMetricExportInterval())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> from(Map.of("OTEL_METRIC_EXPORT_INTERVAL", "-1")).getMetricExportInterval())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metricExportTimeout_fallsBackToGeneralDefault() {
        assertThat(from(Map.of()).getMetricExportTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void metricExportTimeout_fallsBackToGeneralEnvTimeout() {
        // 未提供 Metrics 专用配置时沿用通用 OTEL_EXPORTER_OTLP_TIMEOUT，而非另立 OTEL_METRIC_EXPORT_TIMEOUT
        OtelEnvProperties props = from(Map.of("OTEL_EXPORTER_OTLP_TIMEOUT", "2000"));

        assertThat(props.getMetricExportTimeout()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void metricExportTimeout_springOverrideWinsOverGeneralEnvTimeout() {
        Map<String, String> env = Map.of("OTEL_EXPORTER_OTLP_TIMEOUT", "2000");
        Map<String, String> overrides = Map.of("metric-export-timeout", "8000");
        OtelEnvProperties props = new OtelEnvProperties(env::get, overrides::get, null);

        assertThat(props.getMetricExportTimeout()).isEqualTo(Duration.ofSeconds(8));
        // 覆盖只作用于 Metrics，不改变 Trace 的导出超时
        assertThat(props.getTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(props.toTracerConfig().getExportTimeoutMs()).isEqualTo(2000);
    }

    @Test
    void metricExportTimeout_zeroOrNegativeFailsFast() {
        Map<String, String> zero = Map.of("metric-export-timeout", "0");
        assertThatThrownBy(() -> new OtelEnvProperties(key -> null, zero::get, null).getMetricExportTimeout())
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, String> negative = Map.of("metric-export-timeout", "-5s");
        assertThatThrownBy(() -> new OtelEnvProperties(key -> null, negative::get, null).getMetricExportTimeout())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unsupportedVariables_reportsMetricsOverridesNotInterval() {
        Map<String, String> env = new HashMap<>();
        env.put("OTEL_METRIC_EXPORT_INTERVAL", "15000");
        env.put("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT", "http://other-collector:4318");

        assertThat(from(env).unsupportedVariables())
                .containsExactly("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT");
    }
}
