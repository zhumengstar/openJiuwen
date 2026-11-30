/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Python {@code MODEL_CONFIG_STRATEGY=env} parity
 * ({@code agent_runtime/ir_config/model_config.py:EnvVarModelConfigProvider}): the outbound
 * model name and gateway credentials come from the environment, never from the IR asset id.
 *
 * @since 0.1.3
 */
class StudioModelConfigsEnvStrategyTest {
    private static final String ASSET_ID = "f49ff2c0-e121-41b1-87b6-b9bf249f9e54";

    @AfterEach
    void clearOverrides() {
        System.clearProperty(ModelEnvOverrides.PROP_STRATEGY);
        System.clearProperty(ModelEnvOverrides.PROP_MODEL_NAME);
        System.clearProperty(ModelEnvOverrides.PROP_API_KEY);
        System.clearProperty(ModelEnvOverrides.PROP_API_BASE);
        System.clearProperty(ModelEnvOverrides.PROP_PROVIDER);
    }

    private static void enableEnvStrategy() {
        System.setProperty(ModelEnvOverrides.PROP_STRATEGY, "env");
        System.setProperty(ModelEnvOverrides.PROP_MODEL_NAME, "deepseek-v4.1-flash");
        System.setProperty(ModelEnvOverrides.PROP_API_KEY, "mock-local");
        System.setProperty(ModelEnvOverrides.PROP_API_BASE, "http://127.0.0.1:41340/v1");
    }

    @Test
    void requestModelUsesEnvModelNameInsteadOfAssetId() {
        enableEnvStrategy();

        ModelRequestConfig request = StudioModelConfigs.buildRequest(
                ASSET_ID,
                Map.of("temperature", 0),
                StudioModelConfigs.PROVIDER_DEFAULT_TEMPERATURE,
                StudioModelConfigs.PROVIDER_DEFAULT_TOP_P,
                Map.of(ASSET_ID, Map.of("api_base", "http://asset", "api_key", "asset-key")));

        assertThat(request.getModelName()).isEqualTo("deepseek-v4.1-flash");
    }

    @Test
    void clientUsesEnvGatewayCredentials() {
        enableEnvStrategy();

        ModelClientConfig client = StudioModelConfigs.resolveClient(
                ASSET_ID,
                "LLM",
                Map.of("api_base", "http://asset", "api_key", "asset-key"),
                Map.of(ASSET_ID, Map.of("api_base", "http://asset", "api_key", "asset-key")),
                IllegalStateException::new);

        assertThat(client.getApiBase()).isEqualTo("http://127.0.0.1:41340/v1");
        assertThat(client.getApiKey()).isEqualTo("mock-local");
        assertThat(client.getClientProvider()).isEqualTo("OpenAI");
    }

    @Test
    void withoutEnvStrategyAssetMappingIsUnchanged() {
        ModelRequestConfig request = StudioModelConfigs.buildRequest(
                ASSET_ID, Map.of(), 0.5, 0.5, Map.of(ASSET_ID, Map.of("model_name", "gw-model")));

        assertThat(request.getModelName()).isEqualTo("gw-model");
    }
}
