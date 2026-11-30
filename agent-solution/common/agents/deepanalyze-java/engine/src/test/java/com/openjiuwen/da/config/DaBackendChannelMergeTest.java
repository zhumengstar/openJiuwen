/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * backend map 合成测试：timeout 配置树值与 retry 声明并入 backend map（core 消费键名
 * connect_timeout_seconds/stream_idle_seconds/max_retries），显式 backend 同键不被覆盖，
 * retry 未声明（null）不写入，属性对象持有的原 map 不被改动。
 *
 * @since 0.1.4
 */
class DaBackendChannelMergeTest {
    @Test
    void mergeBackendChannel_defaultTimeout_injectsBothKeys() {
        // Given
        DaProperties properties = new DaProperties();
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then
        assertThat(merged).containsEntry("connect_timeout_seconds", 10)
                .containsEntry("stream_idle_seconds", 600);
    }

    @Test
    void mergeBackendChannel_customTimeout_usesConfiguredValues() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().getTimeout().setConnectSeconds(3);
        properties.getModel().getTimeout().setStreamIdleSeconds(120);
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then
        assertThat(merged).containsEntry("connect_timeout_seconds", 3)
                .containsEntry("stream_idle_seconds", 120);
    }

    @Test
    void mergeBackendChannel_explicitBackendKeys_notOverridden() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().getBackend().put("connect_timeout_seconds", 99);
        properties.getModel().getBackend().put("stream_idle_seconds", 888);
        properties.getModel().getBackend().put("max_retries", 7);
        properties.getModel().getTimeout().setConnectSeconds(3);
        properties.getModel().getRetry().setMaxRetries(5);
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then
        assertThat(merged).containsEntry("connect_timeout_seconds", 99)
                .containsEntry("stream_idle_seconds", 888)
                .containsEntry("max_retries", 7);
    }

    @Test
    void mergeBackendChannel_retryDeclared_writesMaxRetries() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().getRetry().setMaxRetries(5);
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then
        assertThat(merged).containsEntry("max_retries", 5);
    }

    @Test
    void mergeBackendChannel_retryUndeclared_omitsMaxRetries() {
        // Given：retry 未声明（null），不覆盖 core 默认值
        DaProperties properties = new DaProperties();
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then
        assertThat(merged).doesNotContainKey("max_retries");
    }

    @Test
    void mergeBackendChannel_existingEntries_sourceMapUntouched() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().getBackend().put("client_provider", "openai");
        // When
        Map<String, Object> merged = DaEngineConfiguration.mergeBackendChannel(properties);
        // Then：既有键保留，属性对象持有的原 map 不写入合成键（免配置回读污染）
        assertThat(merged).containsEntry("client_provider", "openai");
        assertThat(properties.getModel().getBackend()).doesNotContainKey("connect_timeout_seconds")
                .doesNotContainKey("stream_idle_seconds")
                .doesNotContainKey("max_retries");
    }

    @Test
    void timeoutSetter_nonPositiveValue_failFast() {
        // Given / When / Then：0/负值在绑定期即拒绝（不进 backend map 交给 core 解释）
        DaProperties properties = new DaProperties();
        assertThatThrownBy(() -> properties.getModel().getTimeout().setConnectSeconds(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.getModel().getTimeout().setStreamIdleSeconds(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retrySetter_negativeValue_failFast() {
        // Given / When / Then
        DaProperties properties = new DaProperties();
        assertThatThrownBy(() -> properties.getModel().getRetry().setMaxRetries(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
