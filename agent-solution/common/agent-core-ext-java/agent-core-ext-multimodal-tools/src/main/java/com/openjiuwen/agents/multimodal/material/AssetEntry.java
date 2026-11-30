/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

/**
 * Asset fact held by {@link ImageAssetStore} under its content derived identifier.
 *
 * <p>Implemented by the original and derived asset records so the bounded LRU maps
 * restrict their value type instead of accepting an arbitrary generic.</p>
 *
 * @since 0.1.3
 */
public interface AssetEntry {
    /**
     * Return the content derived asset identifier.
     *
     * @return asset id used as the store key
     */
    String assetId();
}
