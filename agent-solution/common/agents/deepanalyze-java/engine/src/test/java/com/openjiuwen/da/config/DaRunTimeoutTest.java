/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.constants.TimeoutConstants;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.boot.support.EnvironmentPostProcessorApplicationListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

/**
 * 单轮运行时长上限落到 core 两处超时。
 *
 * @since 0.1.3
 */
class DaRunTimeoutTest {
    private String savedProperty;

    @BeforeEach
    void saveProperty() {
        savedProperty = System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);
    }

    @AfterEach
    void restoreProperty() {
        if (savedProperty == null) {
            System.clearProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);
        } else {
            System.setProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS, savedProperty);
        }
        DaRunTimeout.useSeconds(DaRunTimeout.DEFAULT_SECONDS);
    }

    @Test
    void listener_readsEngineKeyAndSetsCoreFrameTimeoutWithMargin() {
        System.clearProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);

        prepareEnvironment(Map.of(DaRunTimeout.PROPERTY, "3540"));

        assertThat(System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS)).isEqualTo("3600000");
    }

    @Test
    void listener_missingKeyUsesDefault() {
        System.clearProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);

        prepareEnvironment(Map.of());

        assertThat(System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS))
                .isEqualTo(String.valueOf((DaRunTimeout.DEFAULT_SECONDS + DaRunTimeout.FRAME_MARGIN_SECONDS) * 1000L));
    }

    @Test
    void explicitSystemProperty_keptAsDeployed() {
        System.setProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS, "7200000");

        long effective = DaRunTimeout.applyCoreFrameTimeout(1800);

        assertThat(System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS)).isEqualTo("7200000");
        assertThat(effective).as("返回 core 实际生效值").isEqualTo(TimeoutConstants.BLOCKING_QUEUE_MS);
    }

    @Test
    void defaults_sleepCapPlusWrapUpBelowRunBelowFrameAndSse() {
        long sleepCap = com.openjiuwen.da.tools.DaBuiltinTools.SleepTool.MAX_SECONDS;

        // 两者相等时最长的一次等待永远做不完
        assertThat(DaRunTimeout.DEFAULT_SECONDS).as("单轮上限 = sleep 上限 + 收尾").isEqualTo(sleepCap + 120L);
        long frameMs = (DaRunTimeout.DEFAULT_SECONDS + DaRunTimeout.FRAME_MARGIN_SECONDS) * 1000L;
        assertThat(frameMs).isEqualTo(1_980_000L);
        assertThat(java.time.Duration.ofMinutes(33).toMillis()).as("application.yml 的 SSE 缺省 33m 不短于帧间隔上限")
                .isGreaterThanOrEqualTo(frameMs);
    }

    @Test
    void rememberSseTimeout_parsesSpringDurationStyles() {
        DaRunTimeout.rememberSseTimeout("33m");
        assertThat(DaRunTimeout.sseTimeoutMillis).isEqualTo(1_980_000L);
        DaRunTimeout.rememberSseTimeout("1980000");
        assertThat(DaRunTimeout.sseTimeoutMillis).as("纯数字按毫秒").isEqualTo(1_980_000L);
        DaRunTimeout.rememberSseTimeout("not-a-duration");
        assertThat(DaRunTimeout.sseTimeoutMillis).isEqualTo(-1L);
        DaRunTimeout.useSeconds(1920);

        assertThat(DaRunTimeout.effectiveSeconds).as("读不懂的 SSE 配置只跳过告警，不影响上限").isEqualTo(1920L);
    }

    @Test
    void listener_remembersSseTimeoutFromEnvironment() {
        System.clearProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);

        prepareEnvironment(Map.of("spring.mvc.async.request-timeout", "31m"));

        assertThat(DaRunTimeout.sseTimeoutMillis).isEqualTo(1_860_000L);
    }

    @Test
    void order_afterConfigLoadingBeforeLogging() {
        int order = new DaRunTimeout().getOrder();

        assertThat(order).isGreaterThan(EnvironmentPostProcessorApplicationListener.DEFAULT_ORDER)
                .isLessThan(LoggingApplicationListener.DEFAULT_ORDER);
    }

    @Test
    void describeAbort_completionTimeoutNamesLimitAndKeepsTimeoutWord() {
        DaRunTimeout.useSeconds(1800);

        assertThat(DaRunTimeout.describeAbort("completion_timeout"))
                .startsWith("单轮运行超过 30 分钟被中止").contains("completion_timeout")
                .contains(DaRunTimeout.PROPERTY).contains("DA_RUN_TIMEOUT_SECONDS");
        assertThat(DaRunTimeout.describeAbort("interrupted")).isEqualTo("本轮运行没有完成就结束了：interrupted");
        DaRunTimeout.useSeconds(20);
        assertThat(DaRunTimeout.describeAbort("completion_timeout")).as("不足整分钟按秒")
                .startsWith("单轮运行超过 20 秒被中止");
    }

    @Test
    void useSeconds_nonPositiveFallsBackToDefault() {
        DaRunTimeout.useSeconds(0);

        assertThat(DaRunTimeout.effectiveSeconds).isEqualTo(DaRunTimeout.DEFAULT_SECONDS);
    }

    @Test
    void describeStreamError_onlyRewritesChunkTimeouts() {
        assertThat(DaRunTimeout.describeStreamError("stream output first stream chunk timeout, timeout=60s"))
                .startsWith("运行中长时间没有新的输出，已中止（stream output first");
        assertThat(DaRunTimeout.describeStreamError("model call failed")).isEqualTo("model call failed");
        assertThat(DaRunTimeout.describeStreamError(null)).isNull();
    }

    @Test
    void taskLoopProperty_defaultsAndRejectsNonPositive() {
        DaProperties.TaskLoop taskLoop = new DaProperties().getTaskLoop();
        assertThat(taskLoop.getRunTimeoutSeconds()).isEqualTo(1920L);

        taskLoop.setRunTimeoutSeconds(-5);
        assertThat(taskLoop.getRunTimeoutSeconds()).isEqualTo(1920L);

        taskLoop.setRunTimeoutSeconds(20);
        assertThat(taskLoop.getRunTimeoutSeconds()).isEqualTo(20L);
    }

    private static void prepareEnvironment(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        new DaRunTimeout().onApplicationEvent(new ApplicationEnvironmentPreparedEvent(
                new DefaultBootstrapContext(), new SpringApplication(), new String[0], environment));
    }
}
