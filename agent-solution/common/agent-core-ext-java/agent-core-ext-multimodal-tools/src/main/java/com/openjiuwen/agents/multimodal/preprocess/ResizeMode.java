/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

/**
 * Target specification mode of a proportional resize.
 *
 * @since 0.1.3
 */
public enum ResizeMode {
    /** Match the given width, height follows proportionally. */
    WIDTH,

    /** Match the given height, width follows proportionally. */
    HEIGHT,

    /** Match the given longest edge, aspect ratio preserved. */
    LONGEST_EDGE,

    /** Multiply both sides by the given factor. */
    SCALE
}
