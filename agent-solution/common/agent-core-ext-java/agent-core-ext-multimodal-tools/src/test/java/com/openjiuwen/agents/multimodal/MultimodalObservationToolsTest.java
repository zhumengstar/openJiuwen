/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Structural tests of the tool factory and card schemas.
 *
 * @since 0.1.3
 */
class MultimodalObservationToolsTest {
    @Test
    void createAllYieldsFiveNamedTools() {
        List<Tool> tools = MultimodalObservationTools.createAll(ObservationToolServices.createDefault());
        assertThat(tools).hasSize(5);
        assertThat(tools).extracting(tool -> tool.getCard().getName()).containsExactly("image_observe", "image_crop",
                "image_rotate", "image_resize", "desktop_screenshot");
    }

    @Test
    void cardsUseNameAsIdAndObjectSchema() {
        List<Tool> tools = MultimodalObservationTools.createAll(ObservationToolServices.createDefault());
        for (Tool tool : tools) {
            assertThat(tool.getCard().getId()).isEqualTo(tool.getCard().getName());
            assertThat(tool.getCard().getDescription()).isNotBlank();
            Map<String, Object> schema = tool.getCard().getInputParams();
            assertThat(schema.get("type")).isEqualTo("object");
            assertThat(ToolOutputs.asMap(schema.get("properties"))).isNotEmpty();
            assertThat(ToolOutputs.asList(schema.get("required"))).isNotNull();
        }
    }
}
