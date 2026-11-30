/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

/**
 * Single geometry operation of a transform chain.
 *
 * @since 0.1.3
 */
public sealed interface TransformOp permits TransformOp.Crop, TransformOp.Rotate, TransformOp.Resize {
    /**
     * Return the stable cache key fragment of this operation.
     *
     * @return canonical key such as {@code crop(0,0,10,10)}
     */
    String key();

    /**
     * Crop to a pixel rectangle interpreted in the current image space, origin top-left.
     *
     * @param x      left offset in pixels, non-negative
     * @param y      top offset in pixels, non-negative
     * @param width  region width in pixels, positive
     * @param height region height in pixels, positive
     */
    record Crop(int x, int y, int width, int height) implements TransformOp {

        /**
         * Validate the region geometry.
         */
        public Crop {
            if (x < 0 || y < 0) {
                throw new IllegalArgumentException("crop origin must be non-negative");
            }
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException("crop size must be positive");
            }
        }

        /**
         * Return the crop key fragment.
         *
         * @return canonical key such as {@code crop(0,0,10,10)}
         */
        @Override
        public String key() {
            return "crop(" + x + "," + y + "," + width + "," + height + ")";
        }
    }

    /**
     * Clockwise rotation with an expanding canvas.
     *
     * @param angleClockwise rotation angle in degrees, normalized to {@code [0, 360)}
     */
    record Rotate(int angleClockwise) implements TransformOp {

        private static final int FULL_CIRCLE = 360;

        /**
         * Normalize the angle to {@code [0, 360)}.
         */
        public Rotate {
            angleClockwise = ((angleClockwise % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE;
        }

        /**
         * Return the rotation key fragment.
         *
         * @return canonical key such as {@code rot(90)}
         */
        @Override
        public String key() {
            return "rot(" + angleClockwise + ")";
        }
    }

    /**
     * Proportional resize towards one target specification.
     *
     * @param mode            target specification mode
     * @param value           target value, pixels for side modes, factor for {@code SCALE},
     *                        longest edge cap for {@code CLARITY}
     * @param isDownscaleOnly when true the operation never enlarges the image
     */
    record Resize(ResizeMode mode, double value, boolean isDownscaleOnly) implements TransformOp {

        /**
         * Validate the target value.
         */
        public Resize {
            if (value <= 0) {
                throw new IllegalArgumentException("resize value must be positive");
            }
        }

        /**
         * Return the resize key fragment.
         *
         * @return canonical key such as {@code resize(width,640.0,false)}
         */
        @Override
        public String key() {
            return "resize(" + mode.name().toLowerCase() + "," + value + "," + isDownscaleOnly + ")";
        }
    }
}
