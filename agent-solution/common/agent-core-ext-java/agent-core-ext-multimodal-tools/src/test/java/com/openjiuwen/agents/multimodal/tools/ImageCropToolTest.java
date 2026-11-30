/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolConfig;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Contract tests of {@code image_crop} on the multimodal compatibility channel.
 *
 * @since 0.1.3
 */
class ImageCropToolTest {
    private static final ObservationToolConfig CONFIG = new ObservationToolConfig(1024 * 1024, 4096 * 1024, 10_000_000L,
            5000, 0.85f, 16, 64);

    private final ObservationToolServices services = ObservationToolServices.create(CONFIG);
    private final ImageCropTool tool = new ImageCropTool(services);

    /**
     * Write a quadrant PNG fixture into the temp directory.
     *
     * @param dir    temp directory for the fixture
     * @param width  fixture width in pixels
     * @param height fixture height in pixels
     * @return the written fixture path
     * @throws Exception when the fixture cannot be written
     */
    private Path samplePng(Path dir, int width, int height) throws Exception {
        return ObservationTestImages.writeTempPng(dir, "sample.png",
                ObservationTestImages.quadrantImage(width, height));
    }

    /**
     * Cast the tool output data payload to a map.
     *
     * @param output tool output to project
     * @return the data payload as a string keyed map
     */
    private static Map<String, Object> dataOf(ToolOutput output) {
        return ToolOutputs.asMap(output.getData());
    }

    /**
     * Extract the asset fact block of a successful output.
     *
     * @param output tool output to project
     * @return the asset fact block
     */
    private static Map<String, Object> assetOf(ToolOutput output) {
        return ToolOutputs.asMap(dataOf(output).get("asset"));
    }

    @Test
    void successPayloadMatchesCompatibilityChannel(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "region",
                Map.of("x", 0, "y", 0, "width", 30, "height", 20), "description", "左上区域")));

        assertThat(output.isSuccess()).isTrue();
        List<Map<String, Object>> multimodal = ToolOutputs.asMapList(dataOf(output).get("multimodal"));
        assertThat(multimodal).hasSize(1);
        assertThat(multimodal.get(0).get("type")).isEqualTo("image");
        assertThat(String.valueOf(multimodal.get(0).get("data_url"))).startsWith("data:image/");
        assertThat(multimodal.get(0).get("label")).isEqualTo("左上区域");
        assertThat(multimodal.get(0).get("source_path")).isEqualTo(file.toString());
        assertThat(String.valueOf(assetOf(output).get("assetId"))).startsWith("img-");
        assertThat(assetOf(output).get("cacheHit")).isEqualTo(false);
        assertThat(assetOf(output).get("width")).isEqualTo(512);
        assertThat(assetOf(output).get("height")).isEqualTo(341);

        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)",
                "resize(longest_edge,512.0,false)");
        assertThat(ToolOutputs.as(transform.get("scaleX"), Double.class)).isEqualTo(
                BigDecimal.valueOf(512).divide(BigDecimal.valueOf(60), MathContext.DECIMAL128).doubleValue());
        assertThat(dataOf(output).get("minSide")).isEqualTo(512);
        assertThat(dataOf(output).get("interpolated")).isEqualTo(true);
        assertThat(dataOf(output).get("croppedLongestSide")).isEqualTo(30);
        assertThat(ToolOutputs.as(dataOf(output).get("effectiveScale"), Double.class)).isEqualTo(
                BigDecimal.valueOf(512).divide(BigDecimal.valueOf(30), MathContext.DECIMAL128).doubleValue());
    }

    @Test
    void minSideZeroKeepsExactCropSize(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "region",
                Map.of("x", 0, "y", 0, "width", 30, "height", 20), "min_side", 0)));

        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(30);
        assertThat(assetOf(output).get("height")).isEqualTo(20);
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)");
        assertThat(dataOf(output).get("croppedLongestSide")).isEqualTo(30);
        assertThat(dataOf(output).get("minSide")).isEqualTo(0);
        assertThat(dataOf(output).get("interpolated")).isEqualTo(false);
        assertThat(dataOf(output)).doesNotContainKey("effectiveScale");
    }

    @Test
    void explicitMinSideUpscalesToRequestedFloor(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "region",
                Map.of("x", 0, "y", 0, "width", 30, "height", 20), "min_side", 1024)));

        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(1024);
        assertThat(assetOf(output).get("height")).isEqualTo(683);
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)",
                "resize(longest_edge,1024.0,false)");
        assertThat(ToolOutputs.as(dataOf(output).get("effectiveScale"), Double.class)).isEqualTo(
                BigDecimal.valueOf(1024).divide(BigDecimal.valueOf(30), MathContext.DECIMAL128).doubleValue());
    }

    @Test
    void cropLargerThanFloorIsNotUpscaled(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 1200, 800);
        ToolOutput output = ToolOutputs.output(tool.invoke(
                Map.of("source", file.toString(), "region", Map.of("x", 0, "y", 0, "width", 600, "height", 400))));

        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(600);
        assertThat(assetOf(output).get("height")).isEqualTo(400);
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,600,400)");
        assertThat(dataOf(output).get("croppedLongestSide")).isEqualTo(600);
        assertThat(dataOf(output).get("minSide")).isEqualTo(512);
        assertThat(dataOf(output).get("interpolated")).isEqualTo(false);
        assertThat(dataOf(output)).doesNotContainKey("effectiveScale");
    }

    @Test
    void negativeMinSideFails(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "region",
                Map.of("x", 0, "y", 0, "width", 30, "height", 20), "min_side", -1)));

        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void differentMinSideDoesNotHitCache(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        Map<String, Object> region = Map.of("x", 5, "y", 5, "width", 10, "height", 10);
        ToolOutput first = ToolOutputs
                .output(tool.invoke(Map.of("source", file.toString(), "region", region, "min_side", 512)));
        ToolOutput second = ToolOutputs
                .output(tool.invoke(Map.of("source", file.toString(), "region", region, "min_side", 1024)));

        assertThat(assetOf(second).get("cacheHit")).isEqualTo(false);
        assertThat(assetOf(second).get("assetId")).isNotEqualTo(assetOf(first).get("assetId"));
        assertThat(assetOf(second).get("width")).isEqualTo(1024);
    }

    @Test
    void secondIdenticalCallHitsCache(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        Map<String, Object> inputs = Map.of("source", file.toString(), "region",
                Map.of("x", 5, "y", 5, "width", 10, "height", 10));
        ToolOutput first = ToolOutputs.output(tool.invoke(inputs));
        ToolOutput second = ToolOutputs.output(tool.invoke(inputs));
        assertThat(assetOf(first).get("cacheHit")).isEqualTo(false);
        assertThat(assetOf(second).get("cacheHit")).isEqualTo(true);
        assertThat(assetOf(second).get("assetId")).isEqualTo(assetOf(first).get("assetId"));
    }

    @Test
    void outOfBoundsRegionFailsWithoutTruncation(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput output = ToolOutputs.output(tool.invoke(
                Map.of("source", file.toString(), "region", Map.of("x", 50, "y", 30, "width", 30, "height", 20))));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
        assertThat(dataOf(output).get("reason")).isEqualTo("CONTENT_INVALID");
        assertThat(dataOf(output).get("message")).asString().contains("不做静默截断");
    }

    @Test
    void missingSourceFails() throws Exception {
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("region", Map.of("x", 0, "y", 0, "width", 10, "height", 10))));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void malformedRegionFails() throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", "whatever.png", "region", "not-a-map")));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void negativeOriginFails() throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(
                Map.of("source", "whatever.png", "region", Map.of("x", -1, "y", 0, "width", 10, "height", 10))));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void chainedCropViaAssetIdRecomposesFromOriginal(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        ToolOutput first = ToolOutputs.output(tool.invoke(
                Map.of("source", file.toString(), "region", Map.of("x", 0, "y", 0, "width", 30, "height", 20))));
        String assetId = String.valueOf(assetOf(first).get("assetId"));
        String originalId = String.valueOf(assetOf(first).get("derivedFrom"));

        ToolOutput second = ToolOutputs.output(tool.invoke(
                Map.of("source", "asset:" + assetId, "region", Map.of("x", 0, "y", 0, "width", 10, "height", 10))));
        assertThat(second.isSuccess()).isTrue();
        assertThat(assetOf(second).get("derivedFrom")).isEqualTo(originalId);
        assertThat(assetOf(second).get("width")).isEqualTo(512);
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(second).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)",
                "resize(longest_edge,512.0,false)", "crop(0,0,10,10)", "resize(longest_edge,512.0,false)");
    }

    @Test
    void streamYieldsSingleResult(@TempDir Path dir) throws Exception {
        Path file = samplePng(dir, 60, 40);
        var iterator = tool
                .stream(Map.of("source", file.toString(), "region", Map.of("x", 0, "y", 0, "width", 10, "height", 10)));
        assertThat(iterator.hasNext()).isTrue();
        assertThat((ToolOutputs.output(iterator.next())).isSuccess()).isTrue();
        assertThat(iterator.hasNext()).isFalse();
    }
}
