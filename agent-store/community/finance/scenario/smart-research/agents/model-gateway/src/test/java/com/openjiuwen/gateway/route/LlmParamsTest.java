/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LlmParams 合并链与 JSON 往返单测（批1 合并链语义锁定）。 */
class LlmParamsTest {
    @Test
    void mergeOrder() {
        // 合并语义：this.merge(higher) → higher 逐字段覆盖（请求级 > agent-def > model_config）
        LlmParams base = new LlmParams(0.3, null, 1024, "auto", null, null, null);
        LlmParams higher = new LlmParams(null, 0.9, null, "off", null, null, null);
        LlmParams merged = base.merge(higher);
        assertEquals(0.3, merged.temperature());    // higher 无 → 保留下层
        assertEquals(0.9, merged.topP());           // higher 有 → 覆盖
        assertEquals(1024, merged.maxTokens());     // 保留下层
        assertEquals("off", merged.thinkingMode()); // 覆盖
    }

    @Test
    void extraMergesPerKey() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("do_sample", false);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("presence_penalty", 0.5);
        LlmParams merged = new LlmParams(null, null, null, null, null, null, a)
                .merge(new LlmParams(null, null, null, null, null, null, b));
        assertEquals(Boolean.FALSE, merged.extra().get("do_sample"));
        assertEquals(0.5, merged.extra().get("presence_penalty"));
    }

    @Test
    void jsonRoundTrip() {
        LlmParams p = new LlmParams(0.7, 0.95, 4096, "on", "high", 4000, null);
        String json = p.toJsonOrNull().orElse(null);
        LlmParams back = LlmParams.fromJsonOrNull(json).orElseThrow();
        assertEquals(0.7, back.temperature());
        assertEquals(0.95, back.topP());
        assertEquals(4096, back.maxTokens());
        assertEquals("on", back.thinkingMode());
        assertEquals("high", back.thinkingEffort());
        assertEquals(4000, back.thinkingBudget());
    }

    @Test
    void fromJsonTolerant() {
        // 脏数据宽容：非 JSON 字符串 / 空 / 非法结构一律 empty（不阻断调用）
        assertTrue(LlmParams.fromJsonOrNull(null).isEmpty());
        assertTrue(LlmParams.fromJsonOrNull("").isEmpty());
        assertTrue(LlmParams.fromJsonOrNull("not-json").isEmpty());
        assertTrue(LlmParams.fromJsonOrNull(123).isEmpty());
        // thinking 字符串简写 + 下划线别名
        LlmParams p = LlmParams.fromJsonOrNull(java.util.Map.of("thinking", "off")).orElseThrow();
        assertEquals("off", p.thinkingMode());
        LlmParams p2 = LlmParams.fromJsonOrNull(java.util.Map.of("thinking",
                java.util.Map.of("mode", "on", "budget_tokens", 4000))).orElseThrow();
        assertEquals("on", p2.thinkingMode());
        assertEquals(4000, p2.thinkingBudget());
    }

    @Test
    void normalizeMode() {
        assertEquals("on", LlmParams.normalizeThinkingMode("enabled"));
        assertEquals("off", LlmParams.normalizeThinkingMode("false"));
        assertEquals("auto", LlmParams.normalizeThinkingMode(null));
        assertEquals("auto", LlmParams.normalizeThinkingMode("unknown"));
    }
}
