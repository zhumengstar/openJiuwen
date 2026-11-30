/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolConfig;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * Unit tests of source resolution, budgets and version semantics.
 *
 * @since 0.1.3
 */
class ImageMaterialServiceTest {
    private static final ObservationToolConfig CONFIG = new ObservationToolConfig(1024 * 1024, 4096, 10_000_000L, 5000,
            0.85f, 8, 16);

    /**
     * Build a service on a fresh store with the tight test budgets.
     *
     * @return the service under test
     */
    private static ImageMaterialService newService() {
        return new ImageMaterialService(CONFIG, new ImageAssetStore(8, 16));
    }

    @Test
    void resolvesLocalFileAndFixesVersion(@TempDir Path dir) throws Exception {
        byte[] bytes = ObservationTestImages.png(ObservationTestImages.quadrantImage(40, 30));
        Path file = dir.resolve("sample.png");
        Files.write(file, bytes);
        ImageMaterialService service = newService();

        MaterialRef first = service.resolve(file.toString());
        assertThat(first.currentWidth()).isEqualTo(40);
        assertThat(first.currentHeight()).isEqualTo(30);
        assertThat(first.isFromCache()).isFalse();
        assertThat(first.original().version()).isEqualTo(ImageMaterialService.sha256Hex(bytes));
        assertThat(first.original().assetId()).startsWith("img-");

        MaterialRef second = service.resolve(file.toString());
        assertThat(second.isFromCache()).isTrue();
        assertThat(second.currentAssetId()).isEqualTo(first.currentAssetId());
    }

    @Test
    void resolvesDataUrl() throws Exception {
        byte[] bytes = ObservationTestImages.png(ObservationTestImages.quadrantImage(20, 10));
        String dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
        MaterialRef ref = newService().resolve(dataUrl);
        assertThat(ref.currentWidth()).isEqualTo(20);
        assertThat(ref.currentHeight()).isEqualTo(10);
    }

    @Test
    void resolvesHttpSource() throws Exception {
        byte[] bytes = ObservationTestImages.png(ObservationTestImages.quadrantImage(16, 8));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/img.png", exchange -> {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/img.png";
            MaterialRef ref = newService().resolve(url);
            assertThat(ref.currentWidth()).isEqualTo(16);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void corruptedBytesFailWithLoadReason() {
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve("data:image/png;base64,"
                + Base64.getEncoder().encodeToString("definitely-not-an-image".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.IMAGE_LOAD_FAILED);
    }

    @Test
    void oversizedLocalFileFailsWithLimitReason(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("big.bin");
        Files.write(file, new byte[8192]);
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve(file.toString())).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.CONTENT_LIMIT_EXCEEDED);
    }

    @Test
    void pixelBudgetCheckedBeforeDecode(@TempDir Path dir) throws Exception {
        ObservationToolConfig tiny = new ObservationToolConfig(1024, 4096, 100, 5000, 0.85f, 8, 16);
        Path file = ObservationTestImages.writeTempPng(dir, "sample.png", ObservationTestImages.quadrantImage(40, 30));
        ImageMaterialService service = new ImageMaterialService(tiny, new ImageAssetStore(8, 16));
        assertThatThrownBy(() -> service.resolve(file.toString())).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getStage()).isEqualTo("precheck");
    }

    @Test
    void exifOrientationSwapsDisplayDimensions(@TempDir Path dir) throws Exception {
        byte[] jpeg = ObservationTestImages.jpeg(ObservationTestImages.quadrantImage(40, 30), 0.9f);
        byte[] rotated = ObservationTestImages.injectExifOrientation(jpeg, 6);
        Path file = dir.resolve("exif6.jpg");
        Files.write(file, rotated);
        MaterialRef ref = newService().resolve(file.toString());
        assertThat(ref.original().exifOrientation()).isEqualTo(6);
        assertThat(ref.currentWidth()).isEqualTo(30);
        assertThat(ref.currentHeight()).isEqualTo(40);
    }

    @Test
    void unknownAssetFailsWithSourceUnresolved() {
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve("asset:img-does-not-exist")).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.SOURCE_UNRESOLVED);
    }

    @Test
    void blankSourceFailsWithContentInvalid() {
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve("   ")).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void ingestDeduplicatesIdenticalBytes() throws Exception {
        ImageMaterialService service = newService();
        byte[] bytes = ObservationTestImages.png(ObservationTestImages.quadrantImage(8, 8));
        ResolvedImage first = service.ingest(bytes);
        ResolvedImage second = service.ingest(bytes.clone());
        assertThat(second.assetId()).isEqualTo(first.assetId());
        assertThat(service.store().originalCount()).isEqualTo(1);
    }

    @Test
    void missingFileFailsWithLoadReason() {
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve("Z:/definitely/missing/file.png"))
                .isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getReason())
                .isEqualTo(MaterialReasons.IMAGE_LOAD_FAILED);
    }

    @Test
    void rawBytesAreCopiedDefensively(@TempDir Path dir) throws Exception {
        BufferedImage image = ObservationTestImages.quadrantImage(10, 10);
        Path file = ObservationTestImages.writeTempPng(dir, "copy.png", image);
        byte[] before = Files.readAllBytes(file);
        ResolvedImage resolved = newService().ingest(before);
        before[0] = 0;
        assertThat(resolved.rawBytes()[0]).isNotEqualTo((byte) 0);
    }

    @Test
    void loadFailureCarriesStage(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("no-such.png");
        ImageMaterialService service = newService();
        assertThatThrownBy(() -> service.resolve(file.toString())).isInstanceOf(ImageMaterialException.class)
                .extracting(ex -> (ToolOutputs.as(ex, ImageMaterialException.class)).getStage()).isEqualTo("load");
    }
}
