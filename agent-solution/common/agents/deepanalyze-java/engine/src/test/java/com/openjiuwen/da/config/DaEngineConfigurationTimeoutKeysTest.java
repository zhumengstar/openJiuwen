/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * 两个超时配置键关系的单测：task-loop 轮次上限小于 workflow 工具承诺时
 * 告警并给出两键现值，配置顺序正常时保持静默。
 * 本测试锁定 {@code warnIfTimeoutKeysInverted} 方法本体，不断言
 * {@code buildDeepAgentConfig} 内的启动期调用。
 */
class DaEngineConfigurationTimeoutKeysTest {
    private final ListAppender<ILoggingEvent> logs = attachAppender();

    private static Logger configurationLogger() {
        if (LoggerFactory.getLogger(DaEngineConfiguration.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaEngineConfiguration");
    }

    private static ListAppender<ILoggingEvent> attachAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        configurationLogger().addAppender(appender);
        return appender;
    }

    /**
     * 收尾摘除探针（不污染后续测试的 logger 挂载）。
     */
    @AfterEach
    void detachAppender() {
        configurationLogger().detachAppender(logs);
        logs.stop();
    }

    @Test
    void invertedKeys_warnWithBothValues() {
        // Given / When：完成上限 600 小于工具承诺 1800，属于配置倒挂
        boolean inverted = DaEngineConfiguration.warnIfTimeoutKeysInverted(600L, 1800);
        // Then：WARN 且两键现值可见（部署方据此校正）
        assertThat(inverted).isTrue();
        boolean warned = false;
        for (ILoggingEvent event : logs.list) {
            String text = event.getFormattedMessage();
            if (text.contains("run-timeout keys inverted") && text.contains("600")
                    && text.contains("1800")) {
                assertThat(event.getLevel()).as("倒挂告警须为 WARN 级").isEqualTo(Level.WARN);
                warned = true;
                break;
            }
        }
        assertThat(warned).as("倒挂告警须含两键现值").isTrue();
    }

    @Test
    void equalKeys_staySilent() {
        // Given / When：相等（1800 == 1800）不属于配置倒挂
        boolean inverted = DaEngineConfiguration.warnIfTimeoutKeysInverted(1800L, 1800);
        // Then
        assertThat(inverted).isFalse();
        assertThat(logs.list).isEmpty();
    }

    @Test
    void orderedKeys_staySilent() {
        // Given / When：缺省序（1920 ≥ 1800）
        boolean inverted = DaEngineConfiguration.warnIfTimeoutKeysInverted(1920L, 1800);
        // Then：无告警
        assertThat(inverted).isFalse();
        assertThat(logs.list).isEmpty();
    }
}
