/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import com.openjiuwen.agents.multimodal.preprocess.TransformChain;

/**
 * Asset entry for a derived (processed) image kept in the {@link ImageAssetStore}.
 *
 * @param assetId         content derived asset identifier
 * @param version         SHA-256 hex digest of the encoded bytes
 * @param format          normalized output format such as {@code jpeg} or {@code png}
 * @param width           output width in pixels
 * @param height          output height in pixels
 * @param originalAssetId asset identifier of the immutable original
 * @param chain           full transform chain composed from the original
 * @param encodeKey       encode options key participating in the cache key
 * @param encodedBytes    single-encode output bytes
 * @since 0.1.3
 */
public record ImageAsset(String assetId, String version, String format, int width, int height, String originalAssetId,
        TransformChain chain, String encodeKey, byte[] encodedBytes) implements AssetEntry {
}
