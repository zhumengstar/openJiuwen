/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModelConfigurationTest {
    @Test
    void providerOnlyFallbackDoesNotExposeAnEmptyModelToFirstTimeSetup() {
        assertThat(ModelConfiguration.resolveProfiles(Map.of(),
                Map.of("LLM_PROVIDER", "OpenAI")::get)).isEmpty();
    }

    @TempDir
    Path temporaryDirectory;

    private Path originalHome;

    @BeforeEach
    void redirectConfiguration() throws Exception {
        originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(new LinkedHashMap<>());
    }

    @AfterEach
    void restoreConfiguration() {
        Paths.setUserHome(originalHome, false);
    }

    @Test
    void resolvesPythonPlaceholdersAndJavaEnvironmentFallbacks() {
        Map<String, String> environment = Map.of(
                "API_BASE", "https://python.example/v1",
                "API_KEY", "python-secret",
                "LLM_MODEL_NAME", "java-model",
                "LLM_PROVIDER", "OpenAI");
        Map<String, Object> profile = profile("${MODEL_NAME}", "${API_BASE}", "${API_KEY}", "${MODEL_PROVIDER}");
        Map<String, Object> config = Map.of("models", Map.of("defaults", List.of(profile)));

        List<ModelConfiguration.ModelProfile> resolved =
                ModelConfiguration.resolveProfiles(config, environment::get);

        assertThat(resolved).singleElement().satisfies(model -> {
            assertThat(model.modelName()).isEqualTo("java-model");
            assertThat(model.apiBase()).isEqualTo("https://python.example/v1");
            assertThat(model.apiKey()).isEqualTo("python-secret");
            assertThat(model.provider()).isEqualTo("OpenAI");
            assertThat(model.toPublicMap()).containsEntry("api_key", ModelConfiguration.MASKED_SECRET)
                    .doesNotContainValue("python-secret");
        });
    }

    @Test
    void ignoresResolvedTemplatePlaceholdersWhenLlmEnvironmentIsConfigured() {
        Map<String, String> environment = Map.of(
                "LLM_API_BASE", "https://models.example.test/v1",
                "LLM_API_KEY", "runtime-secret",
                "LLM_MODEL_NAME", "MiniMax-M3",
                "LLM_PROVIDER", "OpenAI",
                "API_BASE", "https://example.com/compatible-mode/v1",
                "API_KEY", "sk-xxxxxxxxx",
                "MODEL_NAME", "your-model-name");
        Map<String, Object> profile = profile("${MODEL_NAME}", "${API_BASE}", "${API_KEY}",
                "${MODEL_PROVIDER}");

        List<ModelConfiguration.ModelProfile> resolved = ModelConfiguration.resolveProfiles(
                Map.of("models", Map.of("defaults", List.of(profile))), environment::get);

        assertThat(resolved).singleElement().satisfies(model -> {
            assertThat(model.modelName()).isEqualTo("MiniMax-M3");
            assertThat(model.apiBase()).isEqualTo("https://models.example.test/v1");
            assertThat(model.apiKey()).isEqualTo("runtime-secret");
            assertThat(model.provider()).isEqualTo("OpenAI");
        });
    }

    @Test
    void resolvesExplicitContextWindowForActiveModelPayloads() {
        Config.setConfig(Map.of("react", Map.of("context_engine_config",
                Map.of("context_window_tokens", 32768))));

        assertThat(ModelConfiguration.contextWindowTokens("unknown-model")).isEqualTo(32768);
        ModelConfiguration.ModelProfile profile = new ModelConfiguration.ModelProfile(
                "unknown-model", "https://models.example/v1", "secret", "OpenAI",
                0.95D, 0.1D, java.time.Duration.ofSeconds(25), true, "", "", true, 0);
        assertThat(profile.toPublicMap()).containsEntry("context_window_tokens", 32768);
    }

    @Test
    void replaceAllPersistsModelAndPreservesMaskedSecret() throws Exception {
        ModelConfiguration.replaceAll(List.of(Map.of(
                "model_name", "gpt-test",
                "api_base", "https://models.example/v1",
                "api_key", "secret-one",
                "model_provider", "OpenAI",
                "is_default", true)));
        ModelConfiguration.ModelProfile first = ModelConfiguration.active().orElseThrow();

        ModelConfiguration.replaceAll(List.of(Map.of(
                "model_name", "gpt-test-renamed",
                "api_base", "https://models.example/v1",
                "api_key", ModelConfiguration.MASKED_SECRET,
                "model_provider", "OpenAI",
                "origin_index", first.originIndex(),
                "is_default", true)));

        ModelConfiguration.ModelProfile saved = ModelConfiguration.active().orElseThrow();
        assertThat(saved.modelName()).isEqualTo("gpt-test-renamed");
        assertThat(saved.apiKey()).isEqualTo("secret-one");
        assertThat(Files.exists(Paths.getConfigFile())).isTrue();
        Assumptions.assumeTrue(
                java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "POSIX file permissions are unsupported in this environment");
        assertThat(Files.getPosixFilePermissions(Paths.getConfigFile())).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        assertThat(ModelConfiguration.profiles().getFirst().toPublicMap().toString())
                .doesNotContain("secret-one");
    }

    @Test
    void rejectsUnsafeOrIncompleteModelConfiguration() {
        assertThatThrownBy(() -> ModelConfiguration.replaceAll(List.of(Map.of(
                "model_name", "gpt-test",
                "api_base", "file:///tmp/model",
                "api_key", "secret",
                "model_provider", "OpenAI"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTP(S)");
    }

    @Test
    void resolvesAliasesAndChangesRevisionWhenCredentialsRotate() {
        ModelConfiguration.replaceAll(List.of(
                Map.of("model_name", "model-a", "api_base", "https://a.example/v1",
                        "api_key", "secret-a", "model_provider", "OpenAI", "alias", "fast",
                        "is_default", false),
                Map.of("model_name", "model-b", "api_base", "https://b.example/v1",
                        "api_key", "secret-b", "model_provider", "OpenAI", "is_default", true)));

        ModelConfiguration.ModelProfile selected = ModelConfiguration.resolve("fast").orElseThrow();
        String initialRevision = ModelConfiguration.revision(selected);

        assertThat(selected.modelName()).isEqualTo("model-a");
        assertThat(ModelConfiguration.resolve("")).get().extracting(ModelConfiguration.ModelProfile::modelName)
                .isEqualTo("model-b");

        ModelConfiguration.replaceAll(List.of(Map.of(
                "model_name", "model-a", "api_base", "https://a.example/v1",
                "api_key", "rotated-secret", "model_provider", "OpenAI", "alias", "fast",
                "is_default", true)));

        assertThat(ModelConfiguration.revision(ModelConfiguration.resolve("fast").orElseThrow()))
                .isNotEqualTo(initialRevision)
                .doesNotContain("rotated-secret");
    }

    private static Map<String, Object> profile(String modelName, String apiBase, String apiKey, String provider) {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", modelName);
        client.put("api_base", apiBase);
        client.put("api_key", apiKey);
        client.put("client_provider", provider);
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("model_client_config", client);
        profile.put("model_config_obj", Map.of("temperature", 0.7D));
        profile.put("is_default", true);
        return profile;
    }
}
