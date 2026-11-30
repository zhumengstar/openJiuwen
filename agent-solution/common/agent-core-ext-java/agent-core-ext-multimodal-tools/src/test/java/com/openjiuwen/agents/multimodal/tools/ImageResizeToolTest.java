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
import java.util.List;
import java.util.Map;

/**
 * Contract tests of {@code image_resize}.
 *
 * @since 0.1.3
 */
class ImageResizeToolTest {
    private final ObservationToolServices services = ObservationToolServices.createDefault();
    private final ImageResizeTool tool = new ImageResizeTool(services);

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

    /**
     * Extract the canonical transform chain keys of a successful output.
     *
     * @param output tool output to project
     * @return the canonical transform chain keys
     */
    private static List<String> chainOf(ToolOutput output) {
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        return ToolOutputs.asStringList(transform.get("chain"));
    }

    /**
     * Write a 100x80 quadrant PNG fixture.
     *
     * @param dir temp directory for the fixture
     * @return the written fixture path
     * @throws Exception when the fixture cannot be written
     */
    private Path sample(Path dir) throws Exception {
        return ObservationTestImages.writeTempPng(dir, "s.png", ObservationTestImages.quadrantImage(100, 80));
    }

    @Test
    void widthTargetScalesProportionally(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString(), "width", 50)));
        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(50);
        assertThat(assetOf(output).get("height")).isEqualTo(40);
    }

    @Test
    void longestEdgeTarget(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("source", sample(dir).toString(), "longest_edge", 50)));
        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(50);
        assertThat(assetOf(output).get("height")).isEqualTo(40);
    }

    @Test
    void scaleTarget(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString(), "scale", 0.5)));
        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(50);
        assertThat(assetOf(output).get("height")).isEqualTo(40);
    }

    @Test
    void clarityPresetNeverEnlarges(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString(), "clarity", "low")));
        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(100);
        assertThat(assetOf(output).get("height")).isEqualTo(80);
        assertThat(chainOf(output)).containsExactly("resize(longest_edge,1024.0,true)");
    }

    @Test
    void unknownClarityFails(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("source", sample(dir).toString(), "clarity", "ultra")));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void twoTargetsFail(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs
                .output(tool.invoke(Map.of("source", sample(dir).toString(), "width", 50, "scale", 0.5)));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("message")).asString().contains("只能提供一个");
    }

    @Test
    void noTargetFails(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString())));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void scaleAboveTenFails(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString(), "scale", 11)));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }

    @Test
    void nonPositiveWidthFails(@TempDir Path dir) throws Exception {
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", sample(dir).toString(), "width", 0)));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }
}
