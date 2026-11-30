/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import com.openjiuwen.agents.multimodal.preprocess.ImageEncoder;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.imageio.ImageIO;

/**
 * Deterministic image fixtures shared by the observation tool tests.
 *
 * @since 0.1.3
 */
public final class ObservationTestImages {
    /**
     * Static fixture factory; instantiation is not meaningful.
     */
    private ObservationTestImages() {
    }

    /**
     * Build an image with four colored quadrants: red top-left, green top-right,
     * blue bottom-left, yellow bottom-right.
     *
     * @param width  image width
     * @param height image height
     * @return RGB image with distinct quadrant markers
     */
    public static BufferedImage quadrantImage(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            int halfWidth = width / 2;
            int halfHeight = height / 2;
            graphics.setColor(Color.RED);
            graphics.fillRect(0, 0, halfWidth, halfHeight);
            graphics.setColor(Color.GREEN);
            graphics.fillRect(halfWidth, 0, width - halfWidth, halfHeight);
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, halfHeight, halfWidth, height - halfHeight);
            graphics.setColor(Color.YELLOW);
            graphics.fillRect(halfWidth, halfHeight, width - halfWidth, height - halfHeight);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    /**
     * Build an ARGB image with a fully transparent left half and opaque red right half.
     *
     * @param width  image width
     * @param height image height
     * @return image with an alpha channel
     */
    public static BufferedImage alphaImage(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(Color.RED);
            graphics.fillRect(width / 2, 0, width - width / 2, height);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    /**
     * Encode an image as PNG.
     *
     * @param image image to encode
     * @return PNG bytes
     */
    public static byte[] png(BufferedImage image) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", bytes);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return bytes.toByteArray();
    }

    /**
     * Encode an RGB image as JPEG.
     *
     * @param image   image to encode
     * @param quality JPEG quality
     * @return JPEG bytes
     */
    public static byte[] jpeg(BufferedImage image, float quality) {
        try {
            return ImageEncoder.writeJpeg(ImageEncoder.toRgb(image), quality);
        } catch (ImageMaterialException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Decode image bytes.
     *
     * @param bytes encoded bytes
     * @return decoded image
     */
    public static BufferedImage read(byte[] bytes) {
        try {
            return ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * Write PNG bytes into a temp file.
     *
     * @param dir   temp directory
     * @param name  file name
     * @param image image to store
     * @return path of the written file
     * @throws IOException when writing fails
     */
    public static Path writeTempPng(Path dir, String name, BufferedImage image) throws IOException {
        Path file = dir.resolve(name);
        Files.write(file, png(image));
        return file;
    }

    /**
     * Inject an Exif APP1 segment with the given orientation into real JPEG bytes.
     *
     * @param jpegBytes   valid JPEG bytes starting with SOI
     * @param orientation orientation value 1..8
     * @return JPEG bytes carrying the Exif segment right after SOI
     */
    public static byte[] injectExifOrientation(byte[] jpegBytes, int orientation) {
        byte[] tiff = buildTiff(orientation);
        byte[] payload = new byte[6 + tiff.length];
        payload[0] = 'E';
        payload[1] = 'x';
        payload[2] = 'i';
        payload[3] = 'f';
        payload[4] = 0;
        payload[5] = 0;
        System.arraycopy(tiff, 0, payload, 6, tiff.length);
        int segmentLength = payload.length + 2;
        byte[] out = new byte[2 + 2 + 2 + payload.length + jpegBytes.length - 2];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xD8;
        out[2] = (byte) 0xFF;
        out[3] = (byte) 0xE1;
        out[4] = (byte) ((segmentLength >> 8) & 0xFF);
        out[5] = (byte) (segmentLength & 0xFF);
        System.arraycopy(payload, 0, out, 6, payload.length);
        System.arraycopy(jpegBytes, 2, out, 6 + payload.length, jpegBytes.length - 2);
        return out;
    }

    /**
     * Build a big-endian TIFF structure with a single orientation entry.
     *
     * @param orientation orientation value 1..8
     * @return TIFF bytes with IFD0 at offset 8
     */
    private static byte[] buildTiff(int orientation) {
        ByteBuffer buffer = ByteBuffer.allocate(8 + 2 + 12 + 4);
        buffer.put((byte) 'M').put((byte) 'M');
        buffer.putShort((short) 42);
        buffer.putInt(8);
        buffer.putShort((short) 1);
        buffer.putShort((short) 0x0112);
        buffer.putShort((short) 3);
        buffer.putInt(1);
        buffer.putShort((short) orientation);
        buffer.putShort((short) 0);
        buffer.putInt(0);
        return buffer.array();
    }
}
