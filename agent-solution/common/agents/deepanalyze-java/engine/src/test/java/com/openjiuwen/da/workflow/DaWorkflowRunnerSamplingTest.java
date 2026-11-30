/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 成员工厂采样参数单源的解析面：数值与文本输入等价、缺席保持缺省，
 * 非法非空输入回落并留下包含键、原值、运行时类型和有效缺省值的告警。
 */
class DaWorkflowRunnerSamplingTest {
    private final Level previousLevel = runnerLogger().getLevel();
    private final ListAppender<ILoggingEvent> logs = attachAppender();

    /**
     * 收尾摘除探针，避免污染后续测试的 logger 挂载。
     */
    @AfterEach
    void detachAppender() {
        runnerLogger().detachAppender(logs);
        runnerLogger().setLevel(previousLevel);
        logs.stop();
    }

    @Test
    void samplingDouble_readsNumbersAndTrimmedText() {
        Map<String, Object> model = new HashMap<>();
        model.put("temperature", 1);
        model.put("top_p", new StringBuilder(" 0.95 "));
        assertThat(DaWorkflowRunner.samplingDouble(model, "temperature", 0.3)).isPresent();
        assertThat(DaWorkflowRunner.samplingDouble(model, "temperature", 0.3).getAsDouble()).isEqualTo(1.0);
        double topPFallback = ModelRequestConfig.builder().build().getTopP();
        assertThat(DaWorkflowRunner.samplingDouble(model, "top_p", topPFallback)).isPresent();
        assertThat(DaWorkflowRunner.samplingDouble(model, "top_p", topPFallback).getAsDouble()).isEqualTo(0.95);
        assertThat(DaWorkflowRunner.samplingDouble(model, "missing", 0.3)).isEmpty();
    }

    @Test
    void samplingInt_readsNumbersAndTrimmedText() {
        Map<String, Object> model = new HashMap<>();
        model.put("max_tokens", 2048L);
        model.put("text", new StringBuilder(" 1024.9 "));
        assertThat(DaWorkflowRunner.samplingInt(model, "max_tokens", 4000)).isEqualTo(2048);
        assertThat(DaWorkflowRunner.samplingInt(model, "text", 4000)).isEqualTo(1024);
        assertThat(DaWorkflowRunner.samplingInt(model, "missing", 4000)).isEqualTo(4000);
    }

    @Test
    void memberRequestConfig_stringAndNumericInputsMatch() {
        ModelRequestConfig numeric = DaWorkflowRunner.memberRequestConfig(model(1, 0.95, 2048));
        ModelRequestConfig textual = DaWorkflowRunner.memberRequestConfig(
                model(" 1 ", new StringBuilder(" 0.95 "), " 2048 "));
        assertThat(textual.getTemperature()).isEqualTo(numeric.getTemperature()).isEqualTo(1.0);
        assertThat(textual.getTopP()).isEqualTo(numeric.getTopP()).isEqualTo(0.95);
        assertThat(textual.getMaxTokens()).isEqualTo(numeric.getMaxTokens()).isEqualTo(2048);
    }

    @Test
    void memberRequestConfig_absentKeysUseDefaults() {
        ModelRequestConfig fallback = DaWorkflowRunner.memberRequestConfig(model(null, null, null));
        assertThat(fallback.getTemperature()).isEqualTo(0.3);
        assertThat(fallback.getMaxTokens()).isEqualTo(4000);
        assertThat(fallback.getTopP()).isEqualTo(ModelRequestConfig.builder().build().getTopP());
        assertThat(warnings()).isEmpty();
    }

    @Test
    void samplingInt_numericFractionTruncatesWithDebug() {
        Map<String, Object> model = model(null, null, 2048.7);
        assertThat(DaWorkflowRunner.samplingInt(model, "max_tokens", 4000)).isEqualTo(2048);
        assertThat(logs.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(event.getFormattedMessage()).contains("max_tokens", "2048.7", "2048");
        });
    }

    @Test
    void memberRequestConfig_malformedTextWarnsWithFallbacks() {
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model("warm", "wide", "many"));
        double defaultTopP = ModelRequestConfig.builder().build().getTopP();
        assertThat(config.getTemperature()).isEqualTo(0.3);
        assertThat(config.getTopP()).isEqualTo(defaultTopP);
        assertThat(config.getMaxTokens()).isEqualTo(4000);
        assertThat(warnings()).hasSize(3);
        assertWarnFields(warningFor("temperature"), "warm", String.class.getName(), 0.3);
        assertWarnFields(warningFor("top_p"), "wide", String.class.getName(), defaultTopP);
        assertWarnFields(warningFor("max_tokens"), "many", String.class.getName(), 4000);
    }

    @Test
    void memberRequestConfig_nonFiniteTextWarnsWithFallbacks() {
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model("NaN", "Infinity", "1e400"));
        double defaultTopP = ModelRequestConfig.builder().build().getTopP();
        assertThat(config.getTemperature()).isEqualTo(0.3);
        assertThat(config.getTopP()).isEqualTo(defaultTopP);
        assertThat(config.getMaxTokens()).isEqualTo(4000);
        assertThat(warnings()).hasSize(3);
        assertWarnFields(warningFor("temperature"), "NaN", String.class.getName(), 0.3);
        assertWarnFields(warningFor("top_p"), "Infinity", String.class.getName(), defaultTopP);
        assertWarnFields(warningFor("max_tokens"), "1e400", String.class.getName(), 4000);
    }

    @Test
    void memberRequestConfig_unsupportedValuesWarnWithTypes() {
        Object topP = List.of(1);
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model(Boolean.TRUE, topP, Boolean.FALSE));
        assertThat(config.getTemperature()).isEqualTo(0.3);
        assertThat(config.getTopP()).isEqualTo(ModelRequestConfig.builder().build().getTopP());
        assertThat(config.getMaxTokens()).isEqualTo(4000);
        assertThat(warnings()).hasSize(3);
        assertWarnFields(warningFor("temperature"), "true", Boolean.class.getName(), 0.3);
        assertWarnFields(warningFor("top_p"), "[1]", topP.getClass().getName(),
                ModelRequestConfig.builder().build().getTopP());
        assertWarnFields(warningFor("max_tokens"), "false", Boolean.class.getName(), 4000);
    }

    @Test
    void memberRequestConfig_validAndMissingValuesDoNotWarn() {
        DaWorkflowRunner.memberRequestConfig(model(1, 0.95, 2048));
        DaWorkflowRunner.memberRequestConfig(model(" 0.7 ", " 0.8 ", " 1024 "));
        DaWorkflowRunner.memberRequestConfig(model(null, null, null));
        assertThat(warnings()).isEmpty();
    }

    @Test
    void memberRequestConfig_nonFiniteNumbersFallBackWithWarning() {
        // YAML 可载入 .nan/.inf 成 Number——Number 分支与文本分支同口径：非有限即告警回落
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(
                model(Double.NaN, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY));
        double defaultTopP = ModelRequestConfig.builder().build().getTopP();
        assertThat(config.getTemperature()).isEqualTo(0.3);
        assertThat(config.getTopP()).isEqualTo(defaultTopP);
        assertThat(config.getMaxTokens()).isEqualTo(4000);
        assertThat(warnings()).hasSize(3);
        assertWarnFields(warningFor("temperature"), "NaN", Double.class.getName(), 0.3);
        assertWarnFields(warningFor("top_p"), "Infinity", Double.class.getName(), defaultTopP);
        assertWarnFields(warningFor("max_tokens"), "Infinity", Double.class.getName(), 4000);
    }

    @Test
    void memberRequestConfig_outOfDomainNumbersFallBackWithWarning() {
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model(-3, 2.5, 0));
        double defaultTopP = ModelRequestConfig.builder().build().getTopP();
        assertThat(config.getTemperature()).isEqualTo(0.3);
        assertThat(config.getTopP()).isEqualTo(defaultTopP);
        assertThat(config.getMaxTokens()).isEqualTo(4000);
        assertThat(warnings()).hasSize(3);
        assertWarnFields(warningFor("temperature"), "-3", Integer.class.getName(), 0.3);
        assertWarnFields(warningFor("top_p"), "2.5", Double.class.getName(), defaultTopP);
        assertWarnFields(warningFor("max_tokens"), "0", Integer.class.getName(), 4000);
    }

    @Test
    void memberRequestConfig_zeroTopPFallsBackWithWarning() {
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model(null, 0, null));
        double defaultTopP = ModelRequestConfig.builder().build().getTopP();
        assertThat(config.getTopP()).isEqualTo(defaultTopP);
        assertThat(warnings()).hasSize(1);
        assertWarnFields(warningFor("top_p"), "0", Integer.class.getName(), defaultTopP);
    }

    @Test
    void memberRequestConfig_domainBoundariesDoNotWarn() {
        ModelRequestConfig config = DaWorkflowRunner.memberRequestConfig(model(0, 1.0, 1));
        assertThat(config.getTemperature()).isEqualTo(0.0);
        assertThat(config.getTopP()).isEqualTo(1.0);
        assertThat(config.getMaxTokens()).isEqualTo(1);
        assertThat(warnings()).isEmpty();
    }

    private static Map<String, Object> model(Object temperature, Object topP, Object maxTokens) {
        Map<String, Object> model = new HashMap<>();
        model.put("model", "deepseek-v4-pro");
        model.put("temperature", temperature);
        model.put("top_p", topP);
        model.put("max_tokens", maxTokens);
        return model;
    }

    private List<ILoggingEvent> warnings() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    }

    private ILoggingEvent warningFor(String key) {
        return warnings().stream().filter(event -> event.getFormattedMessage().contains(key))
                .findFirst().orElseThrow();
    }

    private static void assertWarnFields(ILoggingEvent event, String value, String type, Number fallback) {
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage()).contains(value, type, String.valueOf(fallback));
    }

    private static ListAppender<ILoggingEvent> attachAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        runnerLogger().setLevel(Level.DEBUG);
        runnerLogger().addAppender(appender);
        return appender;
    }

    private static Logger runnerLogger() {
        if (LoggerFactory.getLogger(DaWorkflowRunner.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaWorkflowRunner");
    }
}
