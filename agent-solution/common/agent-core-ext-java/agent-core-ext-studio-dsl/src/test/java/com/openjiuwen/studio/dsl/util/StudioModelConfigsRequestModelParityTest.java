/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python {@code model_service} parity: look up credentials by asset {@code id}, but send
 * Studio {@code model_name} (e.g. {@code openaiApi|glm4_…}) as HTTP body {@code model}.
 *
 * @since 0.1.3
 */
class StudioModelConfigsRequestModelParityTest {
    private static final String ASSET_ID =
            "shoujiyinhang_glm4_7-flash-w8a8-prefixcache";
    private static final String GATEWAY_NAME =
            "openaiApi|glm4_7-flash-w8a8-prefixcache";

    @Test
    void resolveRequestModelNamePrefersModelNameFromMap() {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("api_base", "http://example/aigc/chat/completions");
        row.put("api_key", "k");
        row.put("model_name", GATEWAY_NAME);
        final Map<String, Object> modelMap = Map.of(ASSET_ID, row);

        assertThat(StudioModelConfigs.resolveRequestModelName(ASSET_ID, modelMap))
                .isEqualTo(GATEWAY_NAME);
    }

    @Test
    void resolveRequestModelNameFallsBackToLookupKey() {
        final Map<String, Object> row = Map.of("api_base", "http://x", "api_key", "k");
        assertThat(StudioModelConfigs.resolveRequestModelName(
                        ASSET_ID, Map.of(ASSET_ID, row)))
                .isEqualTo(ASSET_ID);
        assertThat(StudioModelConfigs.resolveRequestModelName(ASSET_ID, null))
                .isEqualTo(ASSET_ID);
    }

    @Test
    void buildRequestUsesGatewayModelName() {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("model_name", GATEWAY_NAME);
        final ModelRequestConfig cfg =
                StudioModelConfigs.buildRequest(
                        ASSET_ID,
                        Map.of("temperature", 0),
                        StudioModelConfigs.PROVIDER_DEFAULT_TEMPERATURE,
                        StudioModelConfigs.PROVIDER_DEFAULT_TOP_P,
                        Map.of(ASSET_ID, row));
        assertThat(cfg.getModelName()).isEqualTo(GATEWAY_NAME);
    }
}
