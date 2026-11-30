/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

/**
 * Built-in clarity presets mapping to a longest edge cap and a JPEG quality.
 *
 * <p>Presets only downscale; they never enlarge an image, because scaling cannot
 * recover detail that the original does not contain.</p>
 *
 * @since 0.1.3
 */
public enum ClarityPreset {
    /** Small preview: longest edge capped at 1024, JPEG quality 0.75. */
    LOW(1024, 0.75f),

    /** Default observation size: longest edge capped at 2048, JPEG quality 0.85. */
    DEFAULT(2048, 0.85f),

    /** High detail: longest edge capped at 4096, JPEG quality 0.92. */
    HIGH(4096, 0.92f);

    private final int maxSide;
    private final float quality;

    /**
     * Create a preset.
     *
     * @param maxSide longest edge cap in pixels
     * @param quality JPEG quality in {@code (0, 1]}
     */
    ClarityPreset(int maxSide, float quality) {
        this.maxSide = maxSide;
        this.quality = quality;
    }

    /**
     * Return the longest edge cap.
     *
     * @return cap in pixels
     */
    public int maxSide() {
        return maxSide;
    }

    /**
     * Return the JPEG quality.
     *
     * @return quality in {@code (0, 1]}
     */
    public float quality() {
        return quality;
    }

    /**
     * Parse a preset name case-insensitively.
     *
     * @param value preset name such as {@code default}, {@code low} or {@code high}
     * @return the matching preset
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the name is unknown
     */
    public static ClarityPreset parse(String value) throws ImageMaterialException {
        for (ClarityPreset preset : values()) {
            if (preset.name().equalsIgnoreCase(value)) {
                return preset;
            }
        }
        throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                "clarity 仅支持 default/low/high, 实际: " + value);
    }
}
