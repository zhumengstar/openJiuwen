/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Single-encode output writer.
 *
 * <p>Format decision: alpha forces PNG; otherwise the preferred format wins, and
 * {@code auto} keeps a JPEG source as JPEG. Anything else becomes lossless PNG.
 * The algorithm follows the proven encode path of the perception rail in agentcore
 * (RGB flatten, explicit JPEG quality) without reusing its private code.</p>
 *
 * @since 0.1.3
 */
public final class ImageEncoder {
    private static final String FORMAT_JPEG = "jpeg";
    private static final String FORMAT_PNG = "png";

    /**
     * Static single-encode writer; instantiation is not meaningful.
     */
    private ImageEncoder() {
    }

    /**
     * Decide the output format.
     *
     * @param hasAlpha     whether the image to encode carries alpha
     * @param options      encode preferences
     * @param sourceFormat normalized format of the immutable original
     * @return {@code jpeg} or {@code png}
     */
    public static String decideFormat(boolean hasAlpha, EncodeOptions options, String sourceFormat) {
        if (hasAlpha) {
            return FORMAT_PNG;
        }
        if (FORMAT_JPEG.equals(options.preferredFormat())) {
            return FORMAT_JPEG;
        }
        if (FORMAT_PNG.equals(options.preferredFormat())) {
            return FORMAT_PNG;
        }
        boolean isJpegSource = FORMAT_JPEG.equals(sourceFormat) || "jpg".equals(sourceFormat);
        return isJpegSource ? FORMAT_JPEG : FORMAT_PNG;
    }

    /**
     * Encode the image exactly once.
     *
     * @param image   image to encode
     * @param format  decided format from {@link #decideFormat}
     * @param options encode preferences
     * @return encoded bytes
     * @throws ImageMaterialException with {@code IMAGE_PROCESS_FAILED} when encoding fails
     */
    public static byte[] encode(BufferedImage image, String format, EncodeOptions options)
            throws ImageMaterialException {
        if (FORMAT_JPEG.equals(format)) {
            return writeJpeg(toRgb(image), options.jpegQuality());
        }
        return writePng(image);
    }

    /**
     * Flatten an image onto a white RGB canvas when it carries alpha.
     *
     * @param image source image
     * @return RGB image, the same instance when already RGB without alpha
     */
    public static BufferedImage toRgb(BufferedImage image) {
        if (image.getType() == BufferedImage.TYPE_INT_RGB && !image.getColorModel().hasAlpha()) {
            return image;
        }
        BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.drawImage(image, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return rgb;
    }

    /**
     * Write JPEG bytes with an explicit compression quality.
     *
     * @param rgbImage RGB image without alpha
     * @param quality  compression quality in {@code (0, 1]}
     * @return encoded JPEG bytes
     * @throws ImageMaterialException with {@code IMAGE_PROCESS_FAILED} when no writer is available
     */
    public static byte[] writeJpeg(BufferedImage rgbImage, float quality) throws ImageMaterialException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName(FORMAT_JPEG);
        if (!writers.hasNext()) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "encode", "缺少 JPEG 编码器");
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.setOutput(out);
            writer.write(null, new IIOImage(rgbImage, null, null), param);
            out.flush();
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "encode",
                    "JPEG 编码失败: " + ex.getMessage(), ex);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    /**
     * Write lossless PNG bytes.
     *
     * @param image image to encode
     * @return encoded PNG bytes
     * @throws ImageMaterialException with {@code IMAGE_PROCESS_FAILED} when encoding fails
     */
    public static byte[] writePng(BufferedImage image) throws ImageMaterialException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, FORMAT_PNG, bytes)) {
                throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "encode", "缺少 PNG 编码器");
            }
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "encode",
                    "PNG 编码失败: " + ex.getMessage(), ex);
        }
        return bytes.toByteArray();
    }

    /**
     * Build the base64 data URL consumed by the multimodal tool result channel.
     *
     * @param format normalized format such as {@code jpeg} or {@code png}
     * @param bytes  encoded image bytes
     * @return data URL starting with {@code data:image/}
     */
    public static String dataUrl(String format, byte[] bytes) {
        String mime = FORMAT_JPEG.equals(format) ? "image/jpeg" : "image/" + format;
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }
}
