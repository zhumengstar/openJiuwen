/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * DaJson 单测：tool_call 载荷双键取值口径（arguments 在场优先，否则 tool_args）与入参归一
 * （Map 原样 / JSON 文本读对象 / 其余空 Map）。
 */
class DaJsonTest {
    @Test
    void callArguments_argumentsKeyWinsOverToolArgs() {
        // Given / When / Then：core 形态 arguments 在场即取之（哪怕 tool_args 同在），否则取 ToolTrackingRail 的 tool_args
        assertThat(DaJson.callArguments(Map.of("arguments", "{\"skill_name\":\"a\"}", "tool_args", Map.of("x", 1))))
                .isEqualTo("{\"skill_name\":\"a\"}");
        assertThat(DaJson.callArguments(Map.of("tool_args", Map.of("skill_name", "b"))))
                .isEqualTo(Map.of("skill_name", "b"));
        assertThat(DaJson.callArguments(Map.of("tool_name", "skill_invoke"))).isNull();
    }

    @Test
    void argsMap_normalizesMapJsonTextAndOthers() {
        // Given / When / Then：Map 原样；JSON 对象文本解析；非对象 JSON / 畸形文本 / null 归空 Map
        assertThat(DaJson.argsMap(Map.of("k", "v"))).isEqualTo(Map.of("k", "v"));
        assertThat(DaJson.argsMap("{\"k\": \"v\"}")).isEqualTo(Map.of("k", "v"));
        assertThat(DaJson.argsMap("[1, 2]")).isEmpty();
        assertThat(DaJson.argsMap("{not json")).isEmpty();
        assertThat(DaJson.argsMap(null)).isEmpty();
    }
}
