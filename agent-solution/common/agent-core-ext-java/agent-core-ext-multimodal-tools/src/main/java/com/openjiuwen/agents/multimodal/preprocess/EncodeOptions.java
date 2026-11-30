/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

/**
 * Encoding preferences for a single encode pass.
 *
 * @param preferredFormat {@code auto}, {@code jpeg} or {@code png}
 * @param jpegQuality     JPEG quality applied when the output format is JPEG
 * @since 0.1.3
 */
public record EncodeOptions(String preferredFormat, float jpegQuality) {

    /**
     * Validate the fields.
     */
    public EncodeOptions {
        if (jpegQuality <= 0f || jpegQuality > 1f) {
            throw new IllegalArgumentException("jpegQuality must be in (0, 1]");
        }
        if (!"auto".equals(preferredFormat) && !"jpeg".equals(preferredFormat) && !"png".equals(preferredFormat)) {
            throw new IllegalArgumentException("preferredFormat must be auto, jpeg or png");
        }
    }

    /**
     * Build options that follow the source format unless alpha forces PNG.
     *
     * @param jpegQuality JPEG quality for a JPEG outcome
     * @return auto options
     */
    public static EncodeOptions auto(float jpegQuality) {
        return new EncodeOptions("auto", jpegQuality);
    }

    /**
     * Return the cache key fragment of these options.
     *
     * @return stable key such as {@code auto:0.85}
     */
    public String key() {
        return preferredFormat + ":" + jpegQuality;
    }
}
