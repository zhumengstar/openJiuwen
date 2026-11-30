/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Contract tests of {@code image_observe}: order, isolation, limits and caching.
 *
 * @since 0.1.3
 */
class ImageObserveToolTest {
    private final ObservationToolServices services = ObservationToolServices.createDefault();
    private final ImageObserveTool tool = new ImageObserveTool(services);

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
     * Extract the ordered items list of a batch output.
     *
     * @param output tool output to project
     * @return the ordered per-item facts
     */
    private static List<Map<String, Object>> itemsOf(ToolOutput output) {
        return ToolOutputs.asMapList(dataOf(output).get("items"));
    }

    /**
     * Extract the multimodal compatibility channel list of a batch output.
     *
     * @param output tool output to project
     * @return the multimodal compatibility entries
     */
    private static List<Map<String, Object>> multimodalOf(ToolOutput output) {
        return ToolOutputs.asMapList(dataOf(output).get("multimodal"));
    }

    /**
     * Build one images entry carrying only the source.
     *
     * @param source image source locator
     * @return one images entry carrying only the source
     */
    private static Map<String, Object> imageItem(String source) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("source", source);
        return item;
    }

    /**
     * Write three quadrant PNG fixtures of distinct sizes.
     *
     * @param dir temp directory for the fixture
     * @return the written fixture paths in order
     * @throws Exception when a fixture cannot be written
     */
    private List<Path> samples(Path dir) throws Exception {
        List<Path> files = new ArrayList<>();
        files.add(ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40)));
        files.add(ObservationTestImages.writeTempPng(dir, "b.png", ObservationTestImages.quadrantImage(30, 20)));
        files.add(ObservationTestImages.writeTempPng(dir, "c.png", ObservationTestImages.quadrantImage(45, 45)));
        return files;
    }

    @Test
    void keepsInputOrderAcrossItems(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(imageItem(files.get(0).toString()),
                imageItem(files.get(1).toString()), imageItem(files.get(2).toString())))));

        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("total")).isEqualTo(3);
        assertThat(dataOf(output).get("succeeded")).isEqualTo(3);
        List<Map<String, Object>> items = itemsOf(output);
        for (int i = 0; i < 3; i++) {
            assertThat(items.get(i).get("index")).isEqualTo(i);
            assertThat(items.get(i).get("status")).isEqualTo("success");
            assertThat(items.get(i).get("source")).isEqualTo(files.get(i).toString());
        }
        assertThat(multimodalOf(output)).hasSize(3);
        assertThat(multimodalOf(output).get(2).get("source_path")).isEqualTo(files.get(2).toString());
        assertThat(String.valueOf(multimodalOf(output).get(0).get("data_url"))).startsWith("data:image/");
    }

    @Test
    void descriptionBecomesLabelAndDefaultLabelCarriesIndex(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        Map<String, Object> described = imageItem(files.get(0).toString());
        described.put("description", "第一张凭证");
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("images", List.of(described, imageItem(files.get(1).toString())))));

        assertThat(multimodalOf(output).get(0).get("label")).isEqualTo("第一张凭证");
        assertThat(multimodalOf(output).get(1).get("label")).isEqualTo("image_observe[1]");
        assertThat(itemsOf(output).get(0).get("description")).isEqualTo("第一张凭证");
    }

    @Test
    void singleItemFailureDoesNotCancelOthers(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(imageItem(files.get(0).toString()),
                imageItem(dir.resolve("missing.png").toString()), imageItem(files.get(2).toString())))));

        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("succeeded")).isEqualTo(2);
        assertThat(dataOf(output).get("failed")).isEqualTo(1);
        List<Map<String, Object>> items = itemsOf(output);
        assertThat(items.get(1).get("status")).isEqualTo("failed");
        Map<String, Object> error = ToolOutputs.asMap(items.get(1).get("error"));
        assertThat(error.get("reason")).isEqualTo("IMAGE_LOAD_FAILED");
        assertThat(multimodalOf(output)).hasSize(2);
        assertThat(multimodalOf(output).get(1).get("source_path")).isEqualTo(files.get(2).toString());
    }

    @Test
    void outOfBoundsRegionFailsOnlyThatItem(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        Map<String, Object> bad = imageItem(files.get(0).toString());
        bad.put("region", Map.of("x", 55, "y", 35, "width", 20, "height", 20));
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("images", List.of(bad, imageItem(files.get(1).toString())))));

        assertThat(output.isSuccess()).isTrue();
        assertThat(itemsOf(output).get(0).get("status")).isEqualTo("failed");
        assertThat(itemsOf(output).get(1).get("status")).isEqualTo("success");
    }

    @Test
    void allItemsFailedFailsTheBatch(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images",
                List.of(imageItem(dir.resolve("x1.png").toString()), imageItem(dir.resolve("x2.png").toString())))));

        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("全部 2 张图片观察失败");
        assertThat(dataOf(output).get("succeeded")).isEqualTo(0);
        assertThat(itemsOf(output)).hasSize(2);
    }

    @Test
    void batchAboveTwentyFailsWithoutSplitting(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(8, 8));
        List<Map<String, Object>> images = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            images.add(imageItem(file.toString()));
        }
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", images)));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("CONTENT_LIMIT_EXCEEDED");
        assertThat(output.getError()).contains("不自动拆批");
    }

    @Test
    void emptyOrMissingImagesFailWithContentInvalid() throws Exception {
        ToolOutput empty = ToolOutputs.output(tool.invoke(Map.of("images", List.of())));
        assertThat(empty.isSuccess()).isFalse();
        assertThat(dataOf(empty).get("reason")).isEqualTo("CONTENT_INVALID");
        ToolOutput missing = ToolOutputs.output(tool.invoke(Map.of()));
        assertThat(missing.isSuccess()).isFalse();
        assertThat(dataOf(missing).get("reason")).isEqualTo("CONTENT_INVALID");
    }

    @Test
    void regionRotationClarityComposeCanonicalChain(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40));
        Map<String, Object> request = imageItem(file.toString());
        request.put("region", Map.of("x", 0, "y", 0, "width", 30, "height", 20));
        request.put("rotation", 90);
        request.put("clarity", "low");
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(request))));

        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> item = itemsOf(output).get(0);
        Map<String, Object> asset = ToolOutputs.asMap(item.get("asset"));
        assertThat(asset.get("width")).isEqualTo(341);
        assertThat(asset.get("height")).isEqualTo(512);
        Map<String, Object> transform = ToolOutputs.asMap(item.get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)", "rot(90)",
                "resize(longest_edge,512.0,false)", "resize(longest_edge,1024.0,true)");
        assertThat(item.get("interpolated")).isEqualTo(true);
        assertThat(item.get("croppedLongestSide")).isEqualTo(30);
    }

    @Test
    void regionFloorDisabledByZeroMinSide(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40));
        Map<String, Object> request = imageItem(file.toString());
        request.put("region", Map.of("x", 0, "y", 0, "width", 30, "height", 20));
        request.put("min_side", 0);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(request))));

        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> item = itemsOf(output).get(0);
        Map<String, Object> asset = ToolOutputs.asMap(item.get("asset"));
        assertThat(asset.get("width")).isEqualTo(30);
        assertThat(asset.get("height")).isEqualTo(20);
        Map<String, Object> transform = ToolOutputs.asMap(item.get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)", "rot(0)",
                "resize(longest_edge,2048.0,true)");
        assertThat(item.get("croppedLongestSide")).isEqualTo(30);
        assertThat(item.get("minSide")).isEqualTo(0);
        assertThat(item.get("interpolated")).isEqualTo(false);
        assertThat(item).doesNotContainKey("effectiveScale");
    }

    @Test
    void floorRaisesClarityCapAbovePreset(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40));
        Map<String, Object> request = imageItem(file.toString());
        request.put("region", Map.of("x", 0, "y", 0, "width", 30, "height", 20));
        request.put("clarity", "low");
        request.put("min_side", 2000);
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(request))));

        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> item = itemsOf(output).get(0);
        Map<String, Object> asset = ToolOutputs.asMap(item.get("asset"));
        assertThat(asset.get("width")).isEqualTo(2000);
        assertThat(asset.get("height")).isEqualTo(1333);
        Map<String, Object> transform = ToolOutputs.asMap(item.get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("crop(0,0,30,20)", "rot(0)",
                "resize(longest_edge,2000.0,false)", "resize(longest_edge,2000.0,true)");
    }

    @Test
    void itemWithoutRegionCarriesNoUpscaleFacts(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(imageItem(file.toString())))));

        assertThat(output.isSuccess()).isTrue();
        assertThat(itemsOf(output).get(0)).doesNotContainKeys("croppedLongestSide", "minSide", "interpolated",
                "effectiveScale");
    }

    @Test
    void defaultClarityCapsLongestEdge(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "a.png", ObservationTestImages.quadrantImage(60, 40));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("images", List.of(imageItem(file.toString())))));
        Map<String, Object> transform = ToolOutputs.asMap(itemsOf(output).get(0).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("rot(0)",
                "resize(longest_edge,2048.0,true)");
    }

    @Test
    void repeatedBatchHitsCache(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        Map<String, Object> inputs = Map.of("images",
                List.of(imageItem(files.get(0).toString()), imageItem(files.get(1).toString())));
        ToolOutput first = ToolOutputs.output(tool.invoke(inputs));
        ToolOutput second = ToolOutputs.output(tool.invoke(inputs));
        assertThat(first.isSuccess()).isTrue();
        Map<String, Object> asset = ToolOutputs.asMap(itemsOf(second).get(0).get("asset"));
        assertThat(asset.get("cacheHit")).isEqualTo(true);
        Map<String, Object> firstAsset = ToolOutputs.asMap(itemsOf(first).get(0).get("asset"));
        assertThat(asset.get("assetId")).isEqualTo(firstAsset.get("assetId"));
    }

    @Test
    void malformedRotationFailsOnlyThatItem(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        Map<String, Object> bad = imageItem(files.get(0).toString());
        bad.put("rotation", "abc");
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("images", List.of(bad, imageItem(files.get(1).toString())))));
        assertThat(output.isSuccess()).isTrue();
        assertThat(itemsOf(output).get(0).get("status")).isEqualTo("failed");
        assertThat(itemsOf(output).get(1).get("status")).isEqualTo("success");
    }

    @Test
    void streamYieldsSingleBatchResult(@TempDir Path dir) throws Exception {
        List<Path> files = samples(dir);
        var iterator = tool.stream(Map.of("images", List.of(imageItem(files.get(0).toString()))));
        assertThat(iterator.hasNext()).isTrue();
        assertThat((ToolOutputs.output(iterator.next())).isSuccess()).isTrue();
        assertThat(iterator.hasNext()).isFalse();
    }
}
