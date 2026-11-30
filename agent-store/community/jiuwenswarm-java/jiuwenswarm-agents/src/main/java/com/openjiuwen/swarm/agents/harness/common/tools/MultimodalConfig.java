/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Multimodal model configuration helpers.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.multimodal_config}.
 *
 * <p>The Python module reads {@code models.{audio|vision|video|image_gen}.model_config}
 * from {@code config.yaml} and writes the resolved {@code api_key}/{@code api_base}/
 * {@code model_name}/{@code provider} into the matching environment variables
 * ({@code AUDIO_API_KEY}, {@code VISION_API_KEY}, {@code IMAGE_GEN_API_KEY}, etc.).
 *
 * <p><b>STUB:</b> The full YAML-resolution / environment-variable propagation logic is
 * being translated separately. Until that translation lands, every method logs a
 * warning and returns a safe empty/false value so dependent tools
 * ({@link ImageTools}, {@link AudioTools}) compile and run without the real backend.
 * Callers that genuinely need the resolved config fall back to reading the
 * environment variables directly (see {@code _get_vision_api_credentials} etc.).
 *
 * @since 0.2.5
 */
public final class MultimodalConfig {

    private static final Logger LOG = LoggerFactory.getLogger(MultimodalConfig.class);

    private MultimodalConfig() {
    }

    /**
     * Resolve {@code models.audio} config from {@code config.yaml} into the
     * {@code AUDIO_*} environment variables.
     *
     * <p>TODO: translate the full priority cascade (model_config → embed → env).
     *
     * @param configBase the resolved config map (may be {@code null})
     */
    public static void applyAudioModelConfigFromYaml(Map<String, Object> configBase) {
        LOG.warn("MultimodalConfig.applyAudioModelConfigFromYaml stubbed; full translation pending");
    }

    /**
     * Resolve {@code models.vision} config from {@code config.yaml} into the
     * {@code VISION_*} environment variables.
     *
     * <p>TODO: translate the full priority cascade (model_config → embed → env).
     *
     * @param configBase the resolved config map (may be {@code null})
     */
    public static void applyVisionModelConfigFromYaml(Map<String, Object> configBase) {
        LOG.warn("MultimodalConfig.applyVisionModelConfigFromYaml stubbed; full translation pending");
    }

    /**
     * Resolve {@code models.image_gen} config from {@code config.yaml} into the
     * {@code IMAGE_GEN_*} environment variables.
     *
     * <p>TODO: translate the full priority cascade (model_config → embed → env).
     *
     * @param configBase the resolved config map (may be {@code null})
     */
    public static void applyImageGenModelConfigFromYaml(Map<String, Object> configBase) {
        LOG.warn("MultimodalConfig.applyImageGenModelConfigFromYaml stubbed; full translation pending");
    }

    /**
     * Resolve {@code models.video} config from {@code config.yaml} into the
     * {@code VIDEO_*} environment variables.
     *
     * <p>TODO: translate the full priority cascade (model_config → embed → env).
     *
     * @param configBase the resolved config map (may be {@code null})
     */
    public static void applyVideoModelConfigFromYaml(Map<String, Object> configBase) {
        LOG.warn("MultimodalConfig.applyVideoModelConfigFromYaml stubbed; full translation pending");
    }

    /**
     * Whether {@code models.{modelType}} has its own non-empty {@code api_key}.
     *
     * <p>TODO: translate the real check.
     *
     * @param configBase the resolved config map (may be {@code null})
     * @param modelType  one of {@code audio}, {@code vision}, {@code video}
     * @return {@code false} until the full translation lands
     */
    public static boolean dedicatedMultimodalModelConfigured(
            Map<String, Object> configBase, String modelType) {
        LOG.warn("MultimodalConfig.dedicatedMultimodalModelConfigured stubbed; returning false");
        return false;
    }

    /**
     * Read the {@code model_config} (or legacy {@code model_client_config}) for the
     * given model type from a config map.
     *
     * <p>This is the Java equivalent of Python's {@code _get_model_config}. It is kept
     * functional (rather than stubbed) because {@link ImageTools#_invokeModelImageGeneration}
     * relies on it to read {@code api_key}/{@code api_base}/{@code model_name} directly.
     *
     * @param configBase the resolved config map (may be {@code null})
     * @param modelType  model type key under {@code models} (e.g. {@code image_gen})
     * @return the model config map (never {@code null}; empty when absent)
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getModelConfig(Map<String, Object> configBase, String modelType) {
        if (configBase == null) {
            return new LinkedHashMap<>();
        }
        Object rawModels = configBase.get("models");
        if (rawModels instanceof Map<?, ?> models) {
            Object inner = models.get(modelType);
            if (inner instanceof Map<?, ?> innerMap) {
                Object mc = innerMap.get("model_config");
                if (!(mc instanceof Map<?, ?>)) {
                    mc = innerMap.get("model_client_config");
                }
                if (mc instanceof Map<?, ?> mcMap) {
                    return (Map<String, Object>) (Map<String, ?>) mcMap;
                }
            }
            return new LinkedHashMap<>();
        }
        if (rawModels instanceof List<?> list) {
            for (Object block : list) {
                if (block instanceof Map<?, ?> blockMap && blockMap.get(modelType) instanceof Map<?, ?> inner) {
                    Object mc = inner.get("model_config");
                    if (!(mc instanceof Map<?, ?>)) {
                        mc = inner.get("model_client_config");
                    }
                    if (mc instanceof Map<?, ?> mcMap) {
                        return (Map<String, Object>) (Map<String, ?>) mcMap;
                    }
                }
            }
        }
        return new LinkedHashMap<>();
    }
}
