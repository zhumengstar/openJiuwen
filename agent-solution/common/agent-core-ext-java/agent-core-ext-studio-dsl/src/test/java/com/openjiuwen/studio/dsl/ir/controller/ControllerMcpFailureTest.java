/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 控制器 MCP 装配失败测试（FEAT-031 §7）：单个 MCP 组装失败即整体装配失败，
 * 错误码为 CONTROLLER_MCP_ASSEMBLE_FAILED 且消息带 agentId。
 *
 * <p>M-9 起「有 id 无 name」走 name←id 兜底不再失败（oracle ir_converter.py:1179），
 * 故失败项改为 name/id 双缺。
 *
 * @since 0.1.2
 */
class ControllerMcpFailureTest {
    @Test
    void singleMcpFailureFailsWholeAssembly() {
        Map<String, Object> ir = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "agent-1",
                "agentVersion", "0.6.0",
                "agentName", "子1",
                "description", "d",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                        "mcps",
                        List.of(Map.of("url", "http://x"), Map.of("id", "m2", "name", "search"))));

        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        assertThatThrownBy(() -> new ControllerAgentConfigMapper().map(
                ir, ControllerAgentOverrides.none(), ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_MCP_ASSEMBLE_FAILED);
                            assertThat(ex.getMessage()).contains("agent-1");
                            // 失败项无 id/name（双缺），「name/id」提示落在 cause 上
                            assertThat(ex.getCause()).hasMessageContaining("name/id");
                        });
    }
}
