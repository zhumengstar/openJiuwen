/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;
import com.openjiuwen.swarm.common.Paths;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

class AgentCorePromptHookClientTest {
    @TempDir
    private Path temporaryDirectory;

    private Path originalHome;

    @BeforeEach
    void redirectConfiguration() throws Exception {
        originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        Files.createDirectories(Paths.getConfigDir());
    }

    @AfterEach
    void clearModelConfiguration() {
        Config.setConfig(new LinkedHashMap<>());
        Paths.setUserHome(originalHome, false);
    }

    @Test
    void createsAgentCoreRequestFromActiveProfileAndHonorsModelOverride() throws Exception {
        Config.setConfig(modelConfig());
        AtomicReference<ModelProfile> capturedProfile = new AtomicReference<>();
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        AtomicReference<String> capturedModel = new AtomicReference<>();
        AtomicReference<Long> capturedTimeout = new AtomicReference<>();
        AgentCorePromptHookClient client = new AgentCorePromptHookClient((profile, prompt, selectedModel, timeout) -> {
            capturedProfile.set(profile);
            capturedPrompt.set(prompt);
            capturedModel.set(selectedModel);
            capturedTimeout.set(timeout);
            return "approved";
        });

        String result = client.complete("review input", "override-model", 17L);

        assertThat(result).isEqualTo("approved");
        assertThat(capturedPrompt).hasValue("review input");
        assertThat(capturedModel).hasValue("override-model");
        assertThat(capturedTimeout).hasValue(17L);
        ModelClientConfig clientConfig = AgentCorePromptHookClient.clientConfig(capturedProfile.get(), 17L);
        ModelRequestConfig requestConfig = AgentCorePromptHookClient.requestConfig(capturedModel.get());
        assertThat(clientConfig.getClientProvider()).isEqualTo("OpenAI");
        assertThat(clientConfig.getApiBase()).isEqualTo("https://models.example/v1");
        assertThat(clientConfig.getApiKey()).isEqualTo("test-secret");
        assertThat(clientConfig.getTimeout()).isEqualTo(17D);
        assertThat(clientConfig.getMaxRetries()).isZero();
        assertThat(requestConfig.getModelName()).isEqualTo("override-model");
        assertThat(requestConfig.getTemperature()).isZero();
        assertThat(requestConfig.getMaxTokens()).isEqualTo(1024);
    }

    @Test
    void requiresAnActiveModelProfile() {
        Config.setConfig(new LinkedHashMap<>());

        assertThatThrownBy(() -> new AgentCorePromptHookClient().complete("review", null, 10L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not configured");
    }

    @Test
    void extractsTextFromSupportedAgentCoreContentShapes() {
        assertThat(AgentCorePromptHookClient.extractText(null)).isEmpty();
        assertThat(AgentCorePromptHookClient.extractText("plain")).isEqualTo("plain");
        assertThat(AgentCorePromptHookClient.extractText(List.of(
                "first", Map.of("text", "second"), Map.of("ignored", true), 42)))
                .isEqualTo("first\nsecond");
        assertThat(AgentCorePromptHookClient.extractText(42)).isEqualTo("42");
    }

    private static Map<String, Object> modelConfig() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", "profile-model");
        client.put("api_base", "https://models.example/v1");
        client.put("api_key", "test-secret");
        client.put("client_provider", "OpenAI");
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("model_client_config", client);
        profile.put("model_config_obj", Map.of());
        profile.put("is_default", true);
        return new LinkedHashMap<>(Map.of("models", Map.of("defaults", List.of(profile))));
    }
}
