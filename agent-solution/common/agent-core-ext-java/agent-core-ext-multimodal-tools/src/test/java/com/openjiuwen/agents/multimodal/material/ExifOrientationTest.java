/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ObservationTestImages;

import org.junit.jupiter.api.Test;

/**
 * Unit tests of the minimal EXIF orientation parser.
 *
 * @since 0.1.3
 */
class ExifOrientationTest {
    @Test
    void returnsOneForNonJpegBytes() {
        byte[] png = ObservationTestImages.png(ObservationTestImages.quadrantImage(4, 4));
        assertThat(ExifOrientation.read(png)).isEqualTo(1);
    }

    @Test
    void returnsOneWhenExifAbsent() {
        byte[] jpeg = ObservationTestImages.jpeg(ObservationTestImages.quadrantImage(8, 6), 0.9f);
        assertThat(ExifOrientation.read(jpeg)).isEqualTo(1);
    }

    @Test
    void readsInjectedOrientationSix() {
        byte[] jpeg = ObservationTestImages.jpeg(ObservationTestImages.quadrantImage(8, 6), 0.9f);
        byte[] withExif = ObservationTestImages.injectExifOrientation(jpeg, 6);
        assertThat(ExifOrientation.read(withExif)).isEqualTo(6);
    }

    @Test
    void readsInjectedOrientationThree() {
        byte[] jpeg = ObservationTestImages.jpeg(ObservationTestImages.quadrantImage(8, 6), 0.9f);
        byte[] withExif = ObservationTestImages.injectExifOrientation(jpeg, 3);
        assertThat(ExifOrientation.read(withExif)).isEqualTo(3);
    }

    @Test
    void malformedTiffDegradesToOne() {
        byte[] jpeg = ObservationTestImages.jpeg(ObservationTestImages.quadrantImage(8, 6), 0.9f);
        byte[] withExif = ObservationTestImages.injectExifOrientation(jpeg, 6);
        int tiffBase = 10 + 2;
        withExif[tiffBase] = 'X';
        assertThat(ExifOrientation.read(withExif)).isEqualTo(1);
    }

    @Test
    void truncatedBytesDegradeToOne() {
        assertThat(ExifOrientation.read(new byte[]{(byte) 0xFF, (byte) 0xD8})).isEqualTo(1);
        assertThat(ExifOrientation.read(new byte[0])).isEqualTo(1);
        assertThat(ExifOrientation.read(null)).isEqualTo(1);
    }
}
