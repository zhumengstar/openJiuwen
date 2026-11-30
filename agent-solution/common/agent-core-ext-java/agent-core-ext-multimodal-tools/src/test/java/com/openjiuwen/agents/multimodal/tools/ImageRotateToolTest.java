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
import java.util.Map;

/**
 * Contract tests of {@code image_rotate}.
 *
 * @since 0.1.3
 */
class ImageRotateToolTest {
    private final ObservationToolServices services = ObservationToolServices.createDefault();
    private final ImageRotateTool tool = new ImageRotateTool(services);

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
    void rotateNinetySwapsDimensions(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "r.png", ObservationTestImages.quadrantImage(100, 80));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "angle", 90)));
        assertThat(output.isSuccess()).isTrue();
        assertThat(assetOf(output).get("width")).isEqualTo(80);
        assertThat(assetOf(output).get("height")).isEqualTo(100);
    }

    @Test
    void negativeAngleNormalizesToClockwise(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "r.png", ObservationTestImages.quadrantImage(100, 80));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "angle", -90)));
        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("rot(270)");
    }

    @Test
    void missingAngleDefaultsToZero(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "r.png", ObservationTestImages.quadrantImage(100, 80));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString())));
        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> transform = ToolOutputs.asMap(dataOf(output).get("transform"));
        assertThat(ToolOutputs.asStringList(transform.get("chain"))).containsExactly("rot(0)");
        assertThat(assetOf(output).get("width")).isEqualTo(100);
    }

    @Test
    void nonIntegerAngleFails(@TempDir Path dir) throws Exception {
        Path file = ObservationTestImages.writeTempPng(dir, "r.png", ObservationTestImages.quadrantImage(20, 20));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("source", file.toString(), "angle", "abc")));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains("CONTENT_INVALID");
    }
}
