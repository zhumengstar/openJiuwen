/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import com.openjiuwen.agents.multimodal.material.ImageAssetStore;
import com.openjiuwen.agents.multimodal.material.ImageMaterialService;
import com.openjiuwen.agents.multimodal.preprocess.ImagePreprocessor;

/**
 * Shared service bundle so all observation tools use one asset cache and one pipeline.
 *
 * @param config          resource limits and encoding defaults
 * @param store           shared asset store
 * @param materialService shared source resolver
 * @param preprocessor    shared preprocessing pipeline
 * @since 0.1.3
 */
public record ObservationToolServices(ObservationToolConfig config, ImageAssetStore store,
        ImageMaterialService materialService, ImagePreprocessor preprocessor) {

    /**
     * Build a service bundle on a fresh store.
     *
     * @param config resource limits and encoding defaults
     * @return wired services
     */
    public static ObservationToolServices create(ObservationToolConfig config) {
        ImageAssetStore store = new ImageAssetStore(config.maxOriginals(), config.maxDerived());
        ImageMaterialService materialService = new ImageMaterialService(config, store);
        return new ObservationToolServices(config, store, materialService, new ImagePreprocessor(config));
    }

    /**
     * Build a service bundle with default configuration.
     *
     * @return wired services
     */
    public static ObservationToolServices createDefault() {
        return create(ObservationToolConfig.defaultConfig());
    }
}
