/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.config;

import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SwarmAgentConfigurationTest {
    @Test
    void overlaysSharedProfileWhileKeepingRuntimeDefaults() {
        ResolvedLlmConfig base = ResolvedLlmConfig.builder()
                .provider("old")
                .apiKey("old")
                .apiBase("https://old.example/v1")
                .modelName("old")
                .sslVerify(false)
                .systemPrompt("system")
                .temperature(0.1D)
                .topP(0.2D)
                .timeout(Duration.ofSeconds(10))
                .contextWindowLimit(12)
                .maxIterations(4)
                .build();
        ModelProfile profile = new ModelProfile("new-model", "https://new.example/v1", "secret", "OpenAI",
                0.7D, 0.9D, Duration.ofSeconds(30), true, "", "", true, 0);

        ResolvedLlmConfig merged = SwarmAgentConfiguration.mergeModelProfile(base, profile);

        assertThat(merged.getModelName()).isEqualTo("new-model");
        assertThat(merged.getApiBase()).isEqualTo("https://new.example/v1");
        assertThat(merged.getApiKey()).isEqualTo("secret");
        assertThat(merged.getProvider()).isEqualTo("OpenAI");
        assertThat(merged.isSslVerify()).isTrue();
        assertThat(merged.getTemperature()).isEqualTo(0.7D);
        assertThat(merged.getTopP()).isEqualTo(0.9D);
        assertThat(merged.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(merged.getSystemPrompt()).isEqualTo("system");
        assertThat(merged.getContextWindowLimit()).isEqualTo(12);
        assertThat(merged.getMaxIterations()).isEqualTo(4);
    }
}
