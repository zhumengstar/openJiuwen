/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

/**
 * Immutable original image material resolved from a source.
 *
 * <p>{@code width} and {@code height} are the display dimensions after applying
 * EXIF orientation; the raw bytes keep the stored pixel order. The version is the
 * SHA-256 digest of the raw bytes, so a changed file under the same path or URL
 * always becomes a new version.</p>
 *
 * @param assetId         stable asset identifier derived from the content digest
 * @param version         SHA-256 hex digest of the raw bytes
 * @param rawBytes        immutable original bytes
 * @param format          normalized format name such as {@code jpeg} or {@code png}
 * @param width           display width after EXIF orientation
 * @param height          display height after EXIF orientation
 * @param hasAlpha        whether the decoded image carries an alpha channel
 * @param exifOrientation EXIF orientation value 1..8, 1 when absent
 * @since 0.1.3
 */
public record ResolvedImage(String assetId, String version, byte[] rawBytes, String format, int width, int height,
        boolean hasAlpha, int exifOrientation) implements AssetEntry {
}
