/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.common.prompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VisionImageEncoderTest {
    @TempDir
    Path tempDir;

    @Test
    void toDataUrl_downsamplesOversizedImagesAndReencodesAsJpeg() throws IOException {
        Path oversized = tempDir.resolve("big.png");
        Files.write(oversized, pngBytes(2000, 1200));

        String dataUrl = VisionImageEncoder.toDataUrl(oversized, "image/png");

        assertThat(dataUrl).startsWith("data:image/jpeg;base64,");
        String base64 = dataUrl.substring(dataUrl.indexOf(",") + 1);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64)));
        assertThat(decoded).isNotNull();
        assertThat(Math.max(decoded.getWidth(), decoded.getHeight()))
                .isLessThanOrEqualTo(VisionImageEncoder.MAX_EDGE_PX);
        // 2000x1200 keeps its 5:3 aspect ratio within one pixel of integer rounding.
        assertThat(Math.abs(decoded.getWidth() * 3L - decoded.getHeight() * 5L)).isLessThanOrEqualTo(4L);
    }

    @Test
    void toDataUrl_keepsSmallImagesWithoutUpcaling() throws IOException {
        Path small = tempDir.resolve("small.png");
        Files.write(small, pngBytes(320, 200));

        String dataUrl = VisionImageEncoder.toDataUrl(small, "image/png");

        assertThat(dataUrl).startsWith("data:image/jpeg;base64,");
        String base64 = dataUrl.substring(dataUrl.indexOf(",") + 1);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64)));
        assertThat(decoded.getWidth()).isEqualTo(320);
        assertThat(decoded.getHeight()).isEqualTo(200);
    }

    @Test
    void toDataUrl_fallsBackToOriginalBytesWhenUndecodable() throws IOException {
        Path fake = tempDir.resolve("not-really.png");
        byte[] garbage = "definitely-not-an-image".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(fake, garbage);

        String dataUrl = VisionImageEncoder.toDataUrl(fake, "image/png");

        assertThat(dataUrl).startsWith("data:image/png;base64,");
        String base64 = dataUrl.substring(dataUrl.indexOf(",") + 1);
        assertThat(Base64.getDecoder().decode(base64)).isEqualTo(garbage);
    }

    @Test
    void toDataUrl_rejectsFilesBeyondTheInlineCap() throws IOException {
        Path oversized = tempDir.resolve("huge.png");
        byte[] chunk = new byte[1024 * 1024];
        try (var out = Files.newOutputStream(oversized)) {
            for (int i = 0; i <= VisionImageEncoder.MAX_BYTES_PER_IMAGE / chunk.length; i++) {
                out.write(chunk);
            }
        }

        assertThatThrownBy(() -> VisionImageEncoder.toDataUrl(oversized, "image/png"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds the 10MB inline cap");
    }

    @Test
    void toDataUrl_rejectsMissingAndEmptyFiles() throws IOException {
        assertThatThrownBy(() -> VisionImageEncoder.toDataUrl(tempDir.resolve("missing.png"), "image/png"))
                .isInstanceOf(FileNotFoundException.class);

        Path empty = tempDir.resolve("empty.png");
        Files.createFile(empty);
        assertThatThrownBy(() -> VisionImageEncoder.toDataUrl(empty, "image/png"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
    }

    private static byte[] pngBytes(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, 0, width, height);
            graphics.setColor(Color.YELLOW);
            graphics.fillRect(width / 4, height / 4, width / 2, height / 2);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
