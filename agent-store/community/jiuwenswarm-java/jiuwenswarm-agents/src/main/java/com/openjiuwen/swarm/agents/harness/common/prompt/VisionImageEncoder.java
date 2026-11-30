/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.common.prompt;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/**
 * Encodes a local image file as the base64 data URI that vision models accept
 * on an {@code image_url} content part, compressing oversized images first.
 *
 * <p>Compression parameters mirror the core multi-modal demo: images are
 * downscaled so the longest edge stays at 1024 px and re-encoded as JPEG at
 * quality 0.85. Files that cannot be decoded fall back to the original bytes
 * with their declared MIME type, so PNG/GIF/WebP inputs stay intact when no
 * re-encode is possible.
 *
 * @since 0.2.5
 */
public final class VisionImageEncoder {
    /** Hard cap for one inline image; larger files are rejected by the caller path. */
    public static final long MAX_BYTES_PER_IMAGE = 10L * 1024 * 1024;
    /** Longest allowed image edge after downscaling. */
    public static final int MAX_EDGE_PX = 1024;
    /** JPEG compression quality for the re-encode path. */
    public static final float JPEG_QUALITY = 0.85F;

    private VisionImageEncoder() {
    }

    /**
     * Read, optionally compress, and base64-encode an image file.
     *
     * @param filePath absolute path to a regular image file
     * @param mimeType declared MIME type of the image (used when re-encoding is
     *                 not possible); must start with {@code image/}
     * @return a {@code data:<mime>;base64,...} URI ready for an {@code image_url} part
     * @throws FileNotFoundException    the path is not a regular file
     * @throws IllegalArgumentException the file exceeds {@link #MAX_BYTES_PER_IMAGE}
     * @throws IOException               reading or encoding failed
     */
    public static String toDataUrl(Path filePath, String mimeType) throws IOException {
        Path normalized = filePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new FileNotFoundException("Image file is missing or not a regular file: " + normalized);
        }
        long size = Files.size(normalized);
        if (size > MAX_BYTES_PER_IMAGE) {
            throw new IllegalArgumentException("Image size " + (size / 1024 / 1024)
                    + "MB exceeds the " + (MAX_BYTES_PER_IMAGE / 1024 / 1024) + "MB inline cap");
        }
        if (size == 0) {
            throw new IllegalArgumentException("Image file is empty: " + normalized);
        }
        byte[] original = Files.readAllBytes(normalized);
        byte[] data;
        String effectiveMime;
        try {
            data = compressToJpeg(original);
            effectiveMime = "image/jpeg";
        } catch (IOException | IllegalArgumentException ex) {
            // Undecodable input keeps the original bytes and declared MIME type.
            data = original;
            effectiveMime = mimeType;
        }
        return "data:" + effectiveMime + ";base64," + Base64.getEncoder().encodeToString(data);
    }

    /**
     * Decode the image, scale it down to {@link #MAX_EDGE_PX} on the longest
     * edge, and re-encode it as quality-rated JPEG.
     *
     * @param original raw image bytes
     * @return re-encoded JPEG bytes
     * @throws IOException               decoding or encoding failed
     * @throws IllegalArgumentException the bytes are not a decodable image
     */
    private static byte[] compressToJpeg(byte[] original) throws IOException {
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(original));
        if (source == null) {
            throw new IllegalArgumentException("Image bytes are not decodable");
        }
        int longestEdge = Math.max(source.getWidth(), source.getHeight());
        int targetWidth = source.getWidth();
        int targetHeight = source.getHeight();
        if (longestEdge > MAX_EDGE_PX) {
            // Integer scaling: multiply before dividing to dodge float drift.
            targetWidth = Math.max(1, source.getWidth() * MAX_EDGE_PX / longestEdge);
            targetHeight = Math.max(1, source.getHeight() * MAX_EDGE_PX / longestEdge);
        }
        BufferedImage rgb = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, targetWidth, targetHeight);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }

        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(JPEG_QUALITY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream imageStream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(imageStream);
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
