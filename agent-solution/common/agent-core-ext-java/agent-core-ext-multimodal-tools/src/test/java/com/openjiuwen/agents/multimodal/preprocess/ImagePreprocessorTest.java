/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolConfig;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.agents.multimodal.material.ImageMaterialService;
import com.openjiuwen.agents.multimodal.material.ResolvedImage;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.image.BufferedImage;

/**
 * Deterministic pixel-level tests of the preprocessing pipeline, without any model.
 *
 * @since 0.1.3
 */
class ImagePreprocessorTest {
    private static final ObservationToolConfig CONFIG = new ObservationToolConfig(1024 * 1024, 4096 * 1024, 10_000_000L,
            5000, 0.85f, 8, 16);
    private static final ImagePreprocessor PREPROCESSOR = new ImagePreprocessor(CONFIG);
    private static final EncodeOptions AUTO = EncodeOptions.auto(0.85f);

    /**
     * Wrap a PNG-encoded image as resolved original material.
     *
     * @param image image to wrap
     * @return a resolved PNG image fixture
     */
    private static ResolvedImage resolvedPng(BufferedImage image) {
        byte[] bytes = ObservationTestImages.png(image);
        return new ResolvedImage("img-test", ImageMaterialService.sha256Hex(bytes), bytes, "png", image.getWidth(),
                image.getHeight(), image.getColorModel().hasAlpha(), 1);
    }

    /**
     * Wrap a JPEG-encoded image as resolved original material.
     *
     * @param image image to wrap
     * @return a resolved JPEG image fixture
     */
    private static ResolvedImage resolvedJpeg(BufferedImage image) {
        byte[] bytes = ObservationTestImages.jpeg(image, 0.9f);
        return new ResolvedImage("img-test-jpg", ImageMaterialService.sha256Hex(bytes), bytes, "jpeg", image.getWidth(),
                image.getHeight(), false, 1);
    }

    @Test
    void identityKeepsGeometryAndPngFormat() throws Exception {
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)),
                TransformChain.identity(), AUTO);
        assertThat(out.width()).isEqualTo(100);
        assertThat(out.height()).isEqualTo(80);
        assertThat(out.format()).isEqualTo("png");
        assertThat(out.scaleX()).isEqualTo(1.0);
    }

    @Test
    void identityKeepsJpegFormat() throws Exception {
        ProcessedImage out = PREPROCESSOR.process(resolvedJpeg(ObservationTestImages.quadrantImage(100, 80)),
                TransformChain.identity(), AUTO);
        assertThat(out.format()).isEqualTo("jpeg");
    }

    @Test
    void cropReturnsExactRegionPixels() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(0, 0, 50, 40));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(50);
        assertThat(out.height()).isEqualTo(40);
        BufferedImage decoded = ObservationTestImages.read(out.bytes());
        assertThat(decoded.getRGB(49, 39)).isEqualTo(Color.RED.getRGB());
    }

    @Test
    void cropBottomRightQuadrantKeepsYellow() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(50, 40, 50, 40));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        BufferedImage decoded = ObservationTestImages.read(out.bytes());
        assertThat(decoded.getRGB(25, 20)).isEqualTo(Color.YELLOW.getRGB());
    }

    @Test
    void cropOutOfBoundsFailsExplicitly() {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(90, 70, 20, 20));
        ResolvedImage original = resolvedPng(ObservationTestImages.quadrantImage(100, 80));
        assertThatThrownBy(() -> PREPROCESSOR.process(original, chain, AUTO)).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void rotateNinetySwapsDimensions() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Rotate(90));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(80);
        assertThat(out.height()).isEqualTo(100);
    }

    @Test
    void rotateFortyFiveExpandsCanvas() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Rotate(45));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(127);
        assertThat(out.height()).isEqualTo(127);
    }

    @Test
    void resizeByWidthKeepsProportion() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Resize(ResizeMode.WIDTH, 50, false));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(50);
        assertThat(out.height()).isEqualTo(40);
        assertThat(out.scaleX()).isEqualTo(0.5);
    }

    @Test
    void resizeByScaleDoubles() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Resize(ResizeMode.SCALE, 2.0, false));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(200);
        assertThat(out.height()).isEqualTo(160);
    }

    @Test
    void downscaleOnlyKeepsSmallerImage() throws Exception {
        TransformChain chain = TransformChain.identity()
                .append(new TransformOp.Resize(ResizeMode.LONGEST_EDGE, 1024, true));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(30, 20)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(30);
        assertThat(out.height()).isEqualTo(20);
    }

    @Test
    void outputSideBudgetEnforced() {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Resize(ResizeMode.WIDTH, 6000, false));
        ResolvedImage original = resolvedPng(ObservationTestImages.quadrantImage(100, 80));
        assertThatThrownBy(() -> PREPROCESSOR.process(original, chain, AUTO)).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.CONTENT_LIMIT_EXCEEDED);
    }

    @Test
    void alphaForcesPngAndPreservesTransparency() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(0, 0, 20, 20));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.alphaImage(40, 20)), chain, AUTO);
        assertThat(out.format()).isEqualTo("png");
        assertThat(out.hasAlpha()).isTrue();
        BufferedImage decoded = ObservationTestImages.read(out.bytes());
        assertThat(decoded.getRGB(5, 5) >>> 24).isZero();
    }

    @Test
    void chainCropThenResizeComposesFromOriginal() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(0, 0, 50, 40))
                .append(new TransformOp.Resize(ResizeMode.WIDTH, 25, false));
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(25);
        assertThat(out.height()).isEqualTo(20);
        BufferedImage decoded = ObservationTestImages.read(out.bytes());
        assertThat(decoded.getRGB(24, 19)).isEqualTo(Color.RED.getRGB());
    }

    @Test
    void orientationSixRotatesDisplayUp() {
        BufferedImage source = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
        source.setRGB(0, 0, Color.RED.getRGB());
        source.setRGB(1, 0, Color.BLUE.getRGB());
        BufferedImage oriented = ImagePreprocessor.applyOrientation(source, 6);
        assertThat(oriented.getWidth()).isEqualTo(1);
        assertThat(oriented.getHeight()).isEqualTo(2);
        assertThat(oriented.getRGB(0, 0)).isEqualTo(Color.RED.getRGB());
        assertThat(oriented.getRGB(0, 1)).isEqualTo(Color.BLUE.getRGB());
    }

    @Test
    void orientationThreeRotatesHalfTurn() {
        BufferedImage source = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
        source.setRGB(0, 0, Color.RED.getRGB());
        source.setRGB(1, 0, Color.BLUE.getRGB());
        BufferedImage oriented = ImagePreprocessor.applyOrientation(source, 3);
        assertThat(oriented.getRGB(0, 0)).isEqualTo(Color.BLUE.getRGB());
        assertThat(oriented.getRGB(1, 0)).isEqualTo(Color.RED.getRGB());
    }

    @Test
    void chainKeyIsStableAndOrderSensitive() {
        TransformChain first = TransformChain.identity().append(new TransformOp.Crop(0, 0, 10, 10))
                .append(new TransformOp.Rotate(90));
        TransformChain second = TransformChain.identity().append(new TransformOp.Rotate(90))
                .append(new TransformOp.Crop(0, 0, 10, 10));
        assertThat(first.canonicalKey()).isNotEqualTo(second.canonicalKey());
        assertThat(TransformChain.identity().canonicalKey()).isEqualTo("identity");
    }

    @Test
    void rotateNegativeAngleNormalizesClockwise() throws Exception {
        TransformChain chain = TransformChain.identity().append(new TransformOp.Rotate(-90));
        assertThat(chain.canonicalKey()).isEqualTo("rot(270)");
        ProcessedImage out = PREPROCESSOR.process(resolvedPng(ObservationTestImages.quadrantImage(100, 80)), chain,
                AUTO);
        assertThat(out.width()).isEqualTo(80);
        assertThat(out.height()).isEqualTo(100);
    }
}
