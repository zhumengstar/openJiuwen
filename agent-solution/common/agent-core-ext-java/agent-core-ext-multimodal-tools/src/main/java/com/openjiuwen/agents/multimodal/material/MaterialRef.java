/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import com.openjiuwen.agents.multimodal.preprocess.TransformChain;

/**
 * Resolution result binding an immutable original, the transform chain already
 * applied and the geometry of the current image.
 *
 * <p>Tool parameters such as crop regions are interpreted in the pixel space of
 * the current image ({@code currentWidth} x {@code currentHeight}). Chained
 * operations recompose from the original instead of re-encoding a derived image.</p>
 *
 * @param original       immutable original material
 * @param chain          transform chain already applied, identity for fresh originals
 * @param currentAssetId asset identifier of the image the caller referenced
 * @param currentVersion content digest of the current encoded image
 * @param currentWidth   width of the current image in pixels
 * @param currentHeight  height of the current image in pixels
 * @param isFromCache    whether the material was served from the asset store
 * @since 0.1.3
 */
public record MaterialRef(ResolvedImage original, TransformChain chain, String currentAssetId, String currentVersion,
        int currentWidth, int currentHeight, boolean isFromCache) {

    /**
     * Build a reference for a freshly resolved or cached original.
     *
     * @param original    resolved original material
     * @param isFromCache whether the original came from the asset store
     * @return reference with an identity transform chain
     */
    public static MaterialRef ofOriginal(ResolvedImage original, boolean isFromCache) {
        return new MaterialRef(original, TransformChain.identity(), original.assetId(), original.version(),
                original.width(), original.height(), isFromCache);
    }

    /**
     * Build a reference for a previously derived asset.
     *
     * @param original resolved original material the derived asset was composed from
     * @param derived  derived asset entry from the store
     * @return reference carrying the derived chain and geometry
     */
    public static MaterialRef ofDerived(ResolvedImage original, ImageAsset derived) {
        return new MaterialRef(original, derived.chain(), derived.assetId(), derived.version(), derived.width(),
                derived.height(), true);
    }
}
