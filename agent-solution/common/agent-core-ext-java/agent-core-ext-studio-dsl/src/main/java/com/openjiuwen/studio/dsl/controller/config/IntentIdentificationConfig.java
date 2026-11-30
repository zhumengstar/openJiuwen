/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

import java.util.Map;

/**
 * Intent identification configuration of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/config.py:IntentIdentificationConfig} dataclass.
 *
 * <p>v1 keeps {@code enable_multi_layer_detection} off and {@code method} defaulting to
 * {@link IntentIdentificationMethod#DEFAULT} (LLM classification); the multi-layer fields
 * {@code enableMultiLayerDetection} / {@code multiLayerIdCfg} are carried through as declared
 * (L2 §5.3 / oracle {@code config.py:183-184}; {@code multi_layer_id_cfg} keeps the raw map,
 * no structural projection — v1 runtime does not consume it).</p>
 *
 * @since 0.1.1
 */
public class IntentIdentificationConfig {
    private IntentIdentificationMethod method = IntentIdentificationMethod.DEFAULT;
    private String id;
    private double threshold;
    private boolean enableMultiLayerDetection;
    private Map<String, Object> multiLayerIdCfg;

    /**
     * method.
     *
     * @return intent identification method
     * @since 0.1.1
     */
    public IntentIdentificationMethod getMethod() {
        return method;
    }

    /**
     * Sets method.
     *
     * @param method intent identification method
     * @since 0.1.1
     */
    public void setMethod(IntentIdentificationMethod method) {
        this.method = method == null ? IntentIdentificationMethod.DEFAULT : method;
    }

    /**
     * id.
     *
     * @return intent id
     * @since 0.1.1
     */
    public String getId() {
        return id;
    }

    /**
     * Sets id.
     *
     * @param id intent id
     * @since 0.1.1
     */
    public void setId(String id) {
        this.id = id;
    }

    /**
     * threshold.
     *
     * @return classification threshold
     * @since 0.1.1
     */
    public double getThreshold() {
        return threshold;
    }

    /**
     * Sets threshold.
     *
     * @param threshold classification threshold
     * @since 0.1.1
     */
    public void setThreshold(double threshold) {
        this.threshold = threshold;
    }

    /**
     * enableMultiLayerDetection.
     *
     * @return whether multi-layer intent detection is enabled
     * @since 0.1.2
     */
    public boolean isEnableMultiLayerDetection() {
        return enableMultiLayerDetection;
    }

    /**
     * Sets enableMultiLayerDetection.
     *
     * @param enableMultiLayerDetection whether multi-layer intent detection is enabled
     * @since 0.1.2
     */
    public void setEnableMultiLayerDetection(boolean enableMultiLayerDetection) {
        this.enableMultiLayerDetection = enableMultiLayerDetection;
    }

    /**
     * multiLayerIdCfg.
     *
     * @return raw multi-layer intent detection config map (carried as declared; may be null)
     * @since 0.1.2
     */
    public Map<String, Object> getMultiLayerIdCfg() {
        return multiLayerIdCfg;
    }

    /**
     * Sets multiLayerIdCfg.
     *
     * @param multiLayerIdCfg raw multi-layer intent detection config map
     * @since 0.1.2
     */
    public void setMultiLayerIdCfg(Map<String, Object> multiLayerIdCfg) {
        this.multiLayerIdCfg = multiLayerIdCfg;
    }
}
