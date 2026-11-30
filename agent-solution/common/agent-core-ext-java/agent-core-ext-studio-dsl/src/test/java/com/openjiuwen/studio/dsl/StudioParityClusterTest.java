/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.studio.dsl.questioner.QuestionerLlmExtractor;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Parity cluster fixes: model defaults, strict extractor JSON, empty model_map.
 *
 * @since 2026-08-28
 */
class StudioParityClusterTest {
    @Test
    void providerRequestDefaults_areHalf() {
        ModelRequestConfig req =
                StudioModelConfigs.buildRequest(
                        "m",
                        Map.of(),
                        StudioModelConfigs.PROVIDER_DEFAULT_TEMPERATURE,
                        StudioModelConfigs.PROVIDER_DEFAULT_TOP_P);
        assertThat(req.getTemperature()).isEqualTo(0.5);
        assertThat(req.getTopP()).isEqualTo(0.5);
    }

    @Test
    void providerRequest_readsMaxTokensAndThinking() {
        ModelRequestConfig req =
                StudioModelConfigs.buildRequest(
                        "m",
                        Map.of("max_tokens", 128, "thinking", Map.of("type", "enabled"), "temperature", 0.2),
                        0.5,
                        0.5);
        assertThat(req.getMaxTokens()).isEqualTo(128);
        assertThat(req.getTemperature()).isEqualTo(0.2);
        assertThat(req.getExtraFields()).containsEntry("thinking", Map.of("type", "enabled"));
    }

    @Test
    void booleanTemperatureCoercedLikePython() {
        ModelRequestConfig req =
                StudioModelConfigs.buildRequest("m", Map.of("temperature", true), 0.5, 0.5);
        assertThat(req.getTemperature()).isEqualTo(1.0);
    }

    @Test
    void emptyModelMapEntry_isNotFound() {
        assertThatThrownBy(
                        () ->
                                StudioModelConfigs.resolveClient(
                                        "missing",
                                        "OpenAI",
                                        Map.of(),
                                        Map.of("other", Map.of("api_key", "k", "api_base", "http://x")),
                                        IllegalStateException::new))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not found in model_map");
        assertThatThrownBy(
                        () ->
                                StudioModelConfigs.resolveClient(
                                        "m",
                                        "OpenAI",
                                        Map.of(),
                                        Map.of("m", Map.of()),
                                        IllegalStateException::new))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not found in model_map");
    }

    @Test
    void extensionPath_doesNotForceClientId() {
        ModelClientConfig cfg =
                StudioModelConfigs.resolveClient(
                        "m1",
                        "OpenAI",
                        Map.of("api_key", "k", "api_base", "http://x", "verify_ssl", false),
                        Map.of(),
                        IllegalStateException::new);
        assertThat(cfg.getApiKey()).isEqualTo("k");
        assertThat(cfg.isVerifySsl()).isFalse();
        // UUID default from core when clientId unset
        assertThat(cfg.getClientId()).isNotBlank();
        assertThat(cfg.getClientId()).isNotEqualTo("m1");
    }

    @Test
    void extractorJson_strictDropsPythonLiteral() {
        assertThat(QuestionerLlmExtractor.parseJsonObjectStrict("{'city': '上海'}")).isEmpty();
        assertThat(QuestionerLlmExtractor.parseJsonObject("{'city': '上海'}"))
                .containsEntry("city", "上海");
        assertThat(QuestionerLlmExtractor.parseJsonObjectStrict("{\"city\":\"上海\"}"))
                .containsEntry("city", "上海");
    }
}
