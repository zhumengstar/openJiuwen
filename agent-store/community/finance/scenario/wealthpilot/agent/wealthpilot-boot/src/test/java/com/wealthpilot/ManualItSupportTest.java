/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ManualItSupport#aggregateText} 的离线回归测试（发现3）。
 *
 * <p>防回归点：error 帧的文本键是 "error"（服务端 SseStreamPump.errorFrame / toFrame(ErrorEvent)
 * 均 put("error",...)，前端 api.ts 读 d.error），此前误读 "message" 导致网关错误文本被静默吞掉、
 * 手工冒烟假绿。本测试不依赖运行中的后端，纯函数级断言。</p>
 */
class ManualItSupportTest {
    @Test
    void aggregateTextCapturesErrorFrameText() {
        // 修复前 error 分支读 f.get("message") → 聚合结果为空，冒烟报绿掩盖网关故障
        List<Map<String, Object>> frames = List.of(
                Map.of("type", "text", "text", "正在获取客户信息"),
                Map.of("type", "error", "error", "无法获取客户信息：网关 500"),
                Map.of("type", "done"));
        assertThat(ManualItSupport.aggregateText(frames))
                .as("error 帧文本必须进入聚合结果（键为 error）")
                .contains("无法获取客户信息：网关 500")
                .contains("正在获取客户信息");
    }

    @Test
    void aggregateTextIgnoresNonContractMessageKey() {
        // 服务端契约不含 error 帧 "message" 键；即使出现也不得被当作错误文本聚合
        Map<String, Object> bogus = new HashMap<>();
        bogus.put("type", "error");
        bogus.put("message", "should-not-appear");
        assertThat(ManualItSupport.aggregateText(List.of(bogus))).doesNotContain("should-not-appear");
    }

    @Test
    void aggregateTextStillCapturesTextFinalAndToolPreview() {
        List<Map<String, Object>> frames = List.of(
                Map.of("type", "text", "text", "T1"),
                Map.of("type", "reasoning", "text", "R1"),
                Map.of("type", "final", "content", "F1"),
                Map.of("type", "tool_call", "tool", Map.of("status", "end", "preview", "已拦截（跨客户访问）")),
                Map.of("type", "done"));
        String agg = ManualItSupport.aggregateText(frames);
        assertThat(agg).contains("T1").contains("R1").contains("F1").contains("已拦截（跨客户访问）");
    }
}
