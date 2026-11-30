/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

/**
 * Outcome of one single-encode processing pass.
 *
 * @param bytes    encoded output bytes
 * @param format   normalized output format such as {@code jpeg} or {@code png}
 * @param width    output width in pixels
 * @param height   output height in pixels
 * @param hasAlpha whether the output carries an alpha channel
 * @param scaleX   output width divided by the oriented original display width
 * @param scaleY   output height divided by the oriented original display height
 * @since 0.1.3
 */
public record ProcessedImage(byte[] bytes, String format, int width, int height, boolean hasAlpha, double scaleX,
        double scaleY) {
}
