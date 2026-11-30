/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolConfig;
import com.openjiuwen.agents.multimodal.material.ResolvedImage;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;

import javax.imageio.ImageIO;

/**
 * Deterministic preprocessing pipeline: decode, EXIF orientation, crop, rotate,
 * resize and exactly one encode pass.
 *
 * <p>Every derived image is recomposed from the immutable original bytes; a chain
 * of tool calls never re-encodes a previously encoded JPEG. Out-of-bounds crops
 * fail explicitly instead of being silently truncated to another region.</p>
 *
 * @since 0.1.3
 */
public final class ImagePreprocessor {
    private static final int RIGHT_ANGLE = 90;

    private final ObservationToolConfig config;

    /**
     * Create the preprocessor.
     *
     * @param config resource limits and encoding defaults
     */
    public ImagePreprocessor(ObservationToolConfig config) {
        this.config = config;
    }

    /**
     * Run the full pipeline for one original and one transform chain.
     *
     * @param original immutable original material
     * @param chain    operations in application order
     * @param encode   encode preferences
     * @return single-encode processing outcome with coordinate scales
     * @throws ImageMaterialException with a structured reason when any step fails
     */
    public ProcessedImage process(ResolvedImage original, TransformChain chain, EncodeOptions encode)
            throws ImageMaterialException {
        BufferedImage image = decode(original.rawBytes());
        image = applyOrientation(image, original.exifOrientation());
        for (TransformOp op : chain.ops()) {
            image = applyOp(image, op);
        }
        boolean hasAlpha = image.getColorModel().hasAlpha();
        String format = ImageEncoder.decideFormat(hasAlpha, encode, original.format());
        byte[] bytes = ImageEncoder.encode(image, format, encode);
        double scaleX = image.getWidth() / (double) original.width();
        double scaleY = image.getHeight() / (double) original.height();
        return new ProcessedImage(bytes, format, image.getWidth(), image.getHeight(), hasAlpha, scaleX, scaleY);
    }

    /**
     * Decode original bytes.
     *
     * @param raw immutable original bytes
     * @return decoded image
     * @throws ImageMaterialException with {@code IMAGE_LOAD_FAILED} when decoding fails
     */
    private BufferedImage decode(byte[] raw) throws ImageMaterialException {
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(raw));
            if (decoded == null) {
                throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "原图解码失败");
            }
            return decoded;
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "原图解码失败: " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Apply one operation of the chain.
     *
     * @param image current image
     * @param op    operation to apply
     * @return the transformed image
     * @throws ImageMaterialException with a structured reason when the operation is invalid
     */
    private BufferedImage applyOp(BufferedImage image, TransformOp op) throws ImageMaterialException {
        if (op instanceof TransformOp.Crop crop) {
            return applyCrop(image, crop);
        }
        if (op instanceof TransformOp.Rotate rotate) {
            return applyRotate(image, rotate.angleClockwise());
        }
        if (op instanceof TransformOp.Resize resize) {
            return applyResize(image, resize);
        }
        throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "process", "未知变换操作: " + op);
    }

    /**
     * Crop with explicit out-of-bounds failure.
     *
     * @param image current image
     * @param crop  crop operation
     * @return copied region as a standalone image
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the region leaves the image
     */
    private BufferedImage applyCrop(BufferedImage image, TransformOp.Crop crop) throws ImageMaterialException {
        if (crop.x() + crop.width() > image.getWidth() || crop.y() + crop.height() > image.getHeight()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "process",
                    "裁剪区域越界: region=(" + crop.x() + "," + crop.y() + "," + crop.width() + "," + crop.height() + ") 图像=("
                            + image.getWidth() + "x" + image.getHeight() + "), 不做静默截断");
        }
        int type = image.getType() == 0 ? BufferedImage.TYPE_INT_ARGB : image.getType();
        BufferedImage copy = new BufferedImage(crop.width(), crop.height(), type);
        Graphics2D graphics = copy.createGraphics();
        try {
            graphics.drawImage(image.getSubimage(crop.x(), crop.y(), crop.width(), crop.height()), 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return copy;
    }

    /**
     * Rotate clockwise with an expanding canvas.
     *
     * @param image current image
     * @param angle normalized clockwise angle in {@code [0, 360)}
     * @return rotated image, the same instance when the angle is 0
     */
    private BufferedImage applyRotate(BufferedImage image, int angle) {
        if (angle == 0) {
            return image;
        }
        int width = image.getWidth();
        int height = image.getHeight();
        double radians = Math.toRadians(angle);
        double cos = Math.abs(Math.cos(radians));
        double sin = Math.abs(Math.sin(radians));
        int targetWidth = Math.max(1, BigDecimal.valueOf(width).multiply(BigDecimal.valueOf(cos))
                .add(BigDecimal.valueOf(height).multiply(BigDecimal.valueOf(sin)))
                .setScale(0, RoundingMode.HALF_UP).intValue());
        int targetHeight = Math.max(1, BigDecimal.valueOf(width).multiply(BigDecimal.valueOf(sin))
                .add(BigDecimal.valueOf(height).multiply(BigDecimal.valueOf(cos)))
                .setScale(0, RoundingMode.HALF_UP).intValue());
        boolean hasAlphaCanvas = image.getColorModel().hasAlpha() || angle % RIGHT_ANGLE != 0;
        BufferedImage canvas = createCanvas(targetWidth, targetHeight, hasAlphaCanvas);
        Graphics2D graphics = canvas.createGraphics();
        try {
            enableInterpolation(graphics);
            AffineTransform transform = new AffineTransform();
            transform.translate(BigDecimal.valueOf(targetWidth).divide(BigDecimal.valueOf(2L)).doubleValue(),
                    BigDecimal.valueOf(targetHeight).divide(BigDecimal.valueOf(2L)).doubleValue());
            transform.rotate(radians);
            transform.translate(-width / 2.0, -height / 2.0);
            graphics.drawImage(image, transform, null);
        } finally {
            graphics.dispose();
        }
        return canvas;
    }

    /**
     * Resize proportionally towards the target specification.
     *
     * @param image  current image
     * @param resize resize operation
     * @return resized image, the same instance when the target equals the current size
     * @throws ImageMaterialException with a structured reason when the target is invalid
     */
    private BufferedImage applyResize(BufferedImage image, TransformOp.Resize resize) throws ImageMaterialException {
        int[] target = computeTargetSize(image, resize);
        if (target.length == 0) {
            return image;
        }
        boolean hasAlphaCanvas = image.getColorModel().hasAlpha();
        BufferedImage canvas = createCanvas(target[0], target[1], hasAlphaCanvas);
        Graphics2D graphics = canvas.createGraphics();
        try {
            enableInterpolation(graphics);
            graphics.drawImage(image, 0, 0, target[0], target[1], null);
        } finally {
            graphics.dispose();
        }
        return canvas;
    }

    /**
     * Compute the proportional target size for a resize operation.
     *
     * @param image  current image
     * @param resize resize operation
     * @return target width and height, or a zero length array when the size must stay unchanged
     * @throws ImageMaterialException with {@code CONTENT_LIMIT_EXCEEDED} or
     *         {@code CONTENT_INVALID} when the target violates the budgets
     */
    private int[] computeTargetSize(BufferedImage image, TransformOp.Resize resize) throws ImageMaterialException {
        int width = image.getWidth();
        int height = image.getHeight();
        double scale;
        switch (resize.mode()) {
            case WIDTH -> scale = resize.value() / (double) width;
            case HEIGHT -> scale = resize.value() / (double) height;
            case LONGEST_EDGE -> {
                scale = resize.value() / (double) Math.max(width, height);
                if (resize.isDownscaleOnly() && scale >= 1.0) {
                    return new int[0];
                }
            }
            case SCALE -> {
                if (resize.value() > 10.0) {
                    throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                            "scale 必须在 (0, 10] 内, 实际 " + resize.value());
                }
                scale = resize.value();
            }
            default -> throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "不支持的缩放模式: " + resize.mode());
        }
        int targetWidth = Math.max(1, BigDecimal.valueOf(width).multiply(BigDecimal.valueOf(scale))
                .setScale(0, RoundingMode.HALF_UP).intValue());
        int targetHeight = Math.max(1, BigDecimal.valueOf(height).multiply(BigDecimal.valueOf(scale))
                .setScale(0, RoundingMode.HALF_UP).intValue());
        if (Math.max(targetWidth, targetHeight) > config.maxOutputSide()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "validate",
                    "输出边长超过上限 " + config.maxOutputSide());
        }
        return new int[]{targetWidth, targetHeight};
    }

    /**
     * Normalize display orientation from the EXIF tag.
     *
     * @param image       decoded image in stored pixel order
     * @param orientation EXIF orientation 1..8
     * @return image in display orientation
     */
    static BufferedImage applyOrientation(BufferedImage image, int orientation) {
        int width = image.getWidth();
        int height = image.getHeight();
        boolean hasAlphaCanvas = image.getColorModel().hasAlpha();
        return switch (orientation) {
            case 2 -> redraw(image, new AffineTransform(-1, 0, 0, 1, width, 0), width, height, hasAlphaCanvas);
            case 3 -> redraw(image, new AffineTransform(-1, 0, 0, -1, width, height), width, height, hasAlphaCanvas);
            case 4 -> redraw(image, new AffineTransform(1, 0, 0, -1, 0, height), width, height, hasAlphaCanvas);
            case 5 -> redraw(image, new AffineTransform(0, 1, 1, 0, 0, 0), height, width, hasAlphaCanvas);
            case 6 -> redraw(image, new AffineTransform(0, 1, -1, 0, height, 0), height, width, hasAlphaCanvas);
            case 7 -> redraw(image, new AffineTransform(0, -1, -1, 0, height, width), height, width, hasAlphaCanvas);
            case 8 -> redraw(image, new AffineTransform(0, -1, 1, 0, 0, width), height, width, hasAlphaCanvas);
            default -> image;
        };
    }

    /**
     * Draw the source through an affine transform onto a new canvas.
     *
     * @param source     source image
     * @param transform  transform mapping source pixels into the destination
     * @param destWidth  destination width
     * @param destHeight destination height
     * @param hasAlphaCanvas  whether the destination keeps an alpha channel
     * @return the redrawn image
     */
    private static BufferedImage redraw(BufferedImage source, AffineTransform transform, int destWidth, int destHeight,
            boolean hasAlphaCanvas) {
        BufferedImage canvas = createCanvas(destWidth, destHeight, hasAlphaCanvas);
        Graphics2D graphics = canvas.createGraphics();
        try {
            enableInterpolation(graphics);
            graphics.drawImage(source, transform, null);
        } finally {
            graphics.dispose();
        }
        return canvas;
    }

    /**
     * Create a canvas, white-filled when it has no alpha channel.
     *
     * @param width     canvas width
     * @param height    canvas height
     * @param hasAlphaCanvas whether to keep an alpha channel
     * @return the new canvas
     */
    private static BufferedImage createCanvas(int width, int height, boolean hasAlphaCanvas) {
        int type = hasAlphaCanvas ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage canvas = new BufferedImage(width, height, type);
        if (!hasAlphaCanvas) {
            Graphics2D graphics = canvas.createGraphics();
            try {
                graphics.setColor(java.awt.Color.WHITE);
                graphics.fillRect(0, 0, width, height);
            } finally {
                graphics.dispose();
            }
        }
        return canvas;
    }

    /**
     * Enable bicubic interpolation and quality rendering on the graphics context.
     *
     * @param graphics context to configure
     */
    private static void enableInterpolation(Graphics2D graphics) {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    }
}
