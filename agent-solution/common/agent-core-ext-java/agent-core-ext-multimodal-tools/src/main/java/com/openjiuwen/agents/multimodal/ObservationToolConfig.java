/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

/**
 * Resource limits and encoding defaults shared by the multimodal observation tools.
 *
 * @param maxDownloadBytes  upper bound for http(s) downloads and data URL payloads
 * @param maxLocalFileBytes upper bound for local file reads
 * @param maxDecodedPixels  upper bound for decoded pixel count, checked before decoding
 * @param maxOutputSide     upper bound for the longest side of a produced image
 * @param jpegQuality       default JPEG compression quality in {@code (0, 1]}
 * @param maxOriginals      capacity of the original asset cache
 * @param maxDerived        capacity of the derived asset cache
 * @since 0.1.3
 */
public record ObservationToolConfig(long maxDownloadBytes, long maxLocalFileBytes, long maxDecodedPixels,
        int maxOutputSide, float jpegQuality, int maxOriginals, int maxDerived) {

    private static final long DEFAULT_MAX_DOWNLOAD_BYTES = 10L * 1024 * 1024;
    private static final long DEFAULT_MAX_LOCAL_FILE_BYTES = 50L * 1024 * 1024;
    private static final long DEFAULT_MAX_DECODED_PIXELS = 50_000_000L;
    private static final int DEFAULT_MAX_OUTPUT_SIDE = 20_000;
    private static final float DEFAULT_JPEG_QUALITY = 0.85f;
    private static final int DEFAULT_MAX_ORIGINALS = 64;
    private static final int DEFAULT_MAX_DERIVED = 256;

    /**
     * Validate the configured bounds.
     */
    public ObservationToolConfig {
        if (maxDownloadBytes <= 0 || maxLocalFileBytes <= 0 || maxDecodedPixels <= 0) {
            throw new IllegalArgumentException("byte and pixel budgets must be positive");
        }
        if (maxOutputSide <= 0 || maxOriginals <= 0 || maxDerived <= 0) {
            throw new IllegalArgumentException("output side and cache capacities must be positive");
        }
        if (jpegQuality <= 0f || jpegQuality > 1f) {
            throw new IllegalArgumentException("jpegQuality must be in (0, 1]");
        }
    }

    /**
     * Return the default configuration.
     *
     * @return configuration with production default limits
     */
    public static ObservationToolConfig defaultConfig() {
        return new ObservationToolConfig(DEFAULT_MAX_DOWNLOAD_BYTES, DEFAULT_MAX_LOCAL_FILE_BYTES,
                DEFAULT_MAX_DECODED_PIXELS, DEFAULT_MAX_OUTPUT_SIDE, DEFAULT_JPEG_QUALITY, DEFAULT_MAX_ORIGINALS,
                DEFAULT_MAX_DERIVED);
    }
}
