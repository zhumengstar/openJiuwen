/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * ControllerIrLoader 测试（FEAT-031 §7）：Map / JSON 字符串加载为只读视图（深拷贝），
 * 非法输入报 CONTROLLER_IR_INVALID，缺失 agentVersion 返回 null。
 *
 * @since 0.1.2
 */
class ControllerIrLoaderTest {
    private static Map<String, Object> validIr() {
        return new HashMap<>(Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "root",
                "agentVersion", "0.6.0",
                "agentName", "根",
                "description", "d",
                "configs", Map.of("mode", "Controller")));
    }

    @Test
    void loadsMapIntoReadOnlyView() {
        Map<String, Object> input = validIr();
        LoadedControllerIr loaded = new ControllerIrLoader().load(input, "ir/root.json");

        assertThat(loaded.sourcePath()).isEqualTo("ir/root.json");
        assertThat(loaded.agentVersion()).isEqualTo("0.6.0");
        assertThat(loaded.ir()).containsEntry("agentId", "root");

        // 深拷贝：改 loaded 视图不影响输入
        loaded.ir().put("mutated", true);
        assertThat(input).doesNotContainKey("mutated");
    }

    @Test
    void loadsJsonString() {
        LoadedControllerIr loaded = new ControllerIrLoader().load(
                "{\"agentId\":\"root\",\"agentVersion\":\"0.6.0\"}", "ir/root.json");
        assertThat(loaded.ir()).containsEntry("agentId", "root");
    }

    @Test
    void rejectsMalformedJson() {
        assertThatThrownBy(() -> new ControllerIrLoader().load("{not json", "ir/bad.json"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_INVALID));
    }

    @Test
    void rejectsUnsupportedInputType() {
        assertThatThrownBy(() -> new ControllerIrLoader().load(42, "ir/root.json"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_INVALID));
    }

    @Test
    void missingAgentVersionYieldsNull() {
        Map<String, Object> input = validIr();
        input.remove("agentVersion");
        LoadedControllerIr loaded = new ControllerIrLoader().load(input, "ir/root.json");
        assertThat(loaded.agentVersion()).isNull();
    }
}
