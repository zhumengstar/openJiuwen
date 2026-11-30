/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.context.processor.compressor.DialogueCompressorConfig;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ContextCompressionRailsTest {

    @Test
    void disabledSwitchBuildsNoRail() {
        assertThat(ContextCompressionRails.buildSingleAgentRail(null, config(false, Map.of())))
                .isNull();
    }

    @Test
    void enabledSwitchBuildsDialogueCompressorRail() {
        ContextProcessorRail rail = ContextCompressionRails.buildSingleAgentRail(null,
                config(true, Map.of()));
        assertThat(rail).isNotNull();
    }

    @Test
    void compressorConfigUsesDefaults() {
        DialogueCompressorConfig compressor = ContextCompressionRails.compressorConfig(
                config(true, Map.of()), null);
        assertThat(compressor.getMessagesThreshold())
                .isEqualTo(ContextCompressionRails.DEFAULT_MESSAGES_THRESHOLD);
        assertThat(compressor.getMessagesToKeep())
                .isEqualTo(ContextCompressionRails.DEFAULT_MESSAGES_TO_KEEP);
        assertThat(compressor.getTokensThreshold())
                .isEqualTo(ContextCompressionRails.DEFAULT_TOKENS_THRESHOLD);
        assertThat(compressor.getCompressionTargetTokens())
                .isEqualTo(ContextCompressionRails.DEFAULT_COMPRESSION_TARGET_TOKENS);
        assertThat(compressor.isKeepLastRound()).isTrue();
        assertThat(compressor.getModelClient()).isNull();
        assertThat(compressor.getModel()).isNull();
    }

    @Test
    void compressorConfigAppliesOverridesAndSessionModel() {
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("messages_threshold", 20);
        overrides.put("tokens_threshold", 8_000);
        overrides.put("keep_last_round", false);
        ResolvedLlmConfig model = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("fixture-key").apiBase("http://127.0.0.1:9")
                .modelName("fixture-model").timeout(Duration.ofSeconds(3)).build();

        DialogueCompressorConfig compressor = ContextCompressionRails.compressorConfig(
                config(true, overrides), model);
        assertThat(compressor.getMessagesThreshold()).isEqualTo(20);
        assertThat(compressor.getTokensThreshold()).isEqualTo(8_000);
        assertThat(compressor.isKeepLastRound()).isFalse();
        assertThat(compressor.getModelClient()).isNotNull();
        assertThat(compressor.getModelClient().getApiKey()).isEqualTo("fixture-key");
        assertThat(compressor.getModelClient().getApiBase()).isEqualTo("http://127.0.0.1:9");
        assertThat(compressor.getModel()).isNotNull();
        assertThat(compressor.getModel().getModelName()).isEqualTo("fixture-model");
    }

    private static Map<String, Object> config(boolean enabled, Map<String, Object> overrides) {
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("enabled", enabled);
        if (overrides != null && !overrides.isEmpty()) {
            engine.put("dialogue_compressor_config", overrides);
        }
        Map<String, Object> react = new LinkedHashMap<>();
        react.put("context_engine_config", engine);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("react", react);
        return config;
    }
}
