/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import com.openjiuwen.gateway.route.LlmParams;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 格式 payload 快照单测矩阵（批1 核心交付）——deepseek/glm/qwen 三家逐字段锁定。
 * 官方文档变更 = 改一条注册记录 + 更新本矩阵（方案 §十.7）。
 */
class PayloadTranslatorSnapshotTest {
    private Map<String, Object> translate(String formatId, LlmParams params, String model) {
        ApiFormatSpec spec = ApiFormatRegistry.get(formatId).orElseThrow();
        assertNotNull(spec, formatId + " 未注册");
        Map<String, Object> payload = new LinkedHashMap<>();
        PayloadTranslator.apply(payload, params, spec, model);
        return payload;
    }

    // ===================== deepseek（thinking.type + 根级 reasoning_effort）=====================

    @Test
    void deepseekOn() {
        Map<String, Object> p = translate("deepseek",
                new LlmParams(0.7, null, 4096, "on", "high", null, null), "deepseek-v4-pro");
        assertEquals("enabled", ((Map<?, ?>) p.get("thinking")).get("type"));
        assertEquals("high", p.get("reasoning_effort"));
        assertEquals(0.7, p.get("temperature"));
        assertEquals(4096, p.get("max_tokens"));
        assertFalse(p.containsKey("enable_thinking"));
    }

    @Test
    void deepseekOff() {
        Map<String, Object> p = translate("deepseek",
                new LlmParams(0.7, null, null, "off", null, null, null), "deepseek-v4-pro");
        assertEquals("disabled", ((Map<?, ?>) p.get("thinking")).get("type"));
        assertFalse(p.containsKey("reasoning_effort"));  // off 时 effort 不发
    }

    @Test
    void deepseekAuto() {
        Map<String, Object> p = translate("deepseek",
                new LlmParams(0.7, null, null, "auto", null, null, null), "deepseek-v4-pro");
        assertFalse(p.containsKey("thinking"));  // auto=不发任何思考字段
    }

    // ===================== glm（thinking.type + 嵌套 effort + 温度≤1 两位小数）=====================

    @Test
    void glmOnWithEffort() {
        Map<String, Object> p = translate("glm",
                new LlmParams(0.7, 0.95, 4096, "on", "high", null, null), "glm-5.2");
        Map<?, ?> thinking = (Map<?, ?>) p.get("thinking");
        assertEquals("enabled", thinking.get("type"));
        assertEquals("high", thinking.get("reasoning_effort"));  // 嵌套
        assertFalse(p.containsKey("reasoning_effort"));          // 不发根级
        assertEquals(0.7, p.get("temperature"));
        assertEquals(0.95, p.get("top_p"));
        assertEquals(4096, p.get("max_tokens"));
    }

    @Test
    void glmClampTemperature() {
        // GLM 温度 [0,1] 限两位小数：1.5 → 1.0；0.123 → 0.12
        Map<String, Object> p = translate("glm",
                new LlmParams(1.5, null, null, "auto", null, null, null), "glm-5.2");
        assertEquals(1.0, p.get("temperature"));
        Map<String, Object> p2 = translate("glm",
                new LlmParams(0.123, null, null, null, null, null, null), "glm-5.2");
        assertEquals(0.12, p2.get("temperature"));
    }

    @Test
    void glm53CannotOff() {
        // 模型族特例：GLM-5.3 恒开思考 → off 不发字段
        Map<String, Object> p = translate("glm",
                new LlmParams(null, null, null, "off", null, null, null), "glm-5.3");
        assertFalse(p.containsKey("thinking"));
        ApiFormatSpec glm = ApiFormatRegistry.get("glm").orElseThrow();
        assertFalse(glm.supportsThinkingToggle("glm-5.3"));
        assertTrue(glm.supportsThinkingToggle("glm-5.2"));
    }

    @Test
    void glmTopPClamp() {
        // GLM top_p [0.01,1]：0 → 0.01
        Map<String, Object> p = translate("glm",
                new LlmParams(null, 0.0, null, null, null, null, null), "glm-5.2");
        assertEquals(0.01, p.get("top_p"));
    }

    // ===================== qwen（根级 enable_thinking + thinking_budget）=====================

    @Test
    void qwenOnWithBudget() {
        Map<String, Object> p = translate("qwen",
                new LlmParams(0.7, null, 8192, "on", null, 4000, null), "qwen3.8-max");
        assertEquals(Boolean.TRUE, p.get("enable_thinking"));
        assertEquals(4000, p.get("thinking_budget"));
        assertFalse(p.containsKey("thinking"));
    }

    @Test
    void qwenOff() {
        Map<String, Object> p = translate("qwen",
                new LlmParams(null, null, null, "off", null, null, null), "qwen3.8-max");
        assertEquals(Boolean.FALSE, p.get("enable_thinking"));
        assertFalse(p.containsKey("thinking_budget"));
    }

    @Test
    void qwenThinkingModelCannotOff() {
        Map<String, Object> p = translate("qwen",
                new LlmParams(null, null, null, "off", null, null, null), "qwen3-235b-a22b-thinking-2507");
        assertFalse(p.containsKey("enable_thinking"));
        assertFalse(p.containsKey("thinking"));
    }

    // ===================== doubao（2026-09-10 核实激活：THINKING_TYPE 仅 on/off）=====================

    @Test
    void doubaoOnOff() {
        // thinking.type enabled/disabled；力度 depth 与 budget 互斥暂不接（不发 reasoning_effort）
        Map<String, Object> on = translate("doubao",
                new LlmParams(null, null, null, "on", null, null, null), "doubao-seed-1-6-250615");
        Map<?, ?> tOn = (Map<?, ?>) on.get("thinking");
        assertEquals("enabled", tOn.get("type"));
        assertFalse(on.containsKey("reasoning_effort"));
        Map<String, Object> off = translate("doubao",
                new LlmParams(null, null, null, "off", null, null, null), "doubao-seed-1-6-250615");
        Map<?, ?> tOff = (Map<?, ?>) off.get("thinking");
        assertEquals("disabled", tOff.get("type"));
    }

    @Test
    void doubaoThinkingModelCannotOff() {
        // 思考专属模型（名字含 thinking）off 不发字段（同 qwen -thinking 口径）
        Map<String, Object> p = translate("doubao",
                new LlmParams(null, null, null, "off", null, null, null), "doubao-1-5-thinking-pro-250228");
        assertFalse(p.containsKey("thinking"));
    }

    // ===================== openai/generic（NONE 不发思考字段）=====================

    @Test
    void openaiNoThinkingField() {
        Map<String, Object> p = translate("openai",
                new LlmParams(0.7, null, null, "on", null, null, null), "gpt-4o");
        assertFalse(p.containsKey("thinking"));
        assertFalse(p.containsKey("enable_thinking"));
    }

    @Test
    void openaiGpt5TokenField() {
        Map<String, Object> p = translate("openai",
                new LlmParams(null, null, 4096, null, null, null, null), "gpt-5");
        assertEquals(4096, p.get("max_completion_tokens"));
        assertFalse(p.containsKey("max_tokens"));
    }

    @Test
    void genericPassthrough() {
        Map<String, Object> p = translate("generic",
                new LlmParams(0.5, null, 1024, "off", null, null, null), "some-model");
        assertEquals(0.5, p.get("temperature"));
        assertEquals(1024, p.get("max_tokens"));
        assertFalse(p.containsKey("thinking"));
    }

    // ===================== extra 逃生舱与 warning =====================

    @Test
    void extraOverlaysFirstClass() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("do_sample", false);
        extra.put("presence_penalty", 0.5);
        Map<String, Object> p = translate("glm",
                new LlmParams(0.7, null, null, null, null, null, extra), "glm-5.2");
        assertEquals(Boolean.FALSE, p.get("do_sample"));
        assertEquals(0.5, p.get("presence_penalty"));
    }

    @Test
    void clampWarningEmitted() {
        ApiFormatSpec spec = ApiFormatRegistry.get("glm").orElseThrow();
        Map<String, Object> payload = new LinkedHashMap<>();
        PayloadTranslator.TranslationResult r = PayloadTranslator.apply(payload,
                new LlmParams(1.5, null, null, null, null, null, null), spec, "glm-5.2");
        assertEquals(1.0, r.payload().get("temperature"));
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("已钳制"));
    }

    // ========== 2026-09-10 交叉复核：模型族 effort 档位收窄 + 思考模式采样无效告警 ==========

    @Test
    void glm53EffortNarrowed_mediumWarnsButStillSent() {
        // GLM-5.3 仅 low/high/max（5.2 七档）：medium 不在模型族档位 → 照发（上游可能拒）但告警
        ApiFormatSpec spec = ApiFormatRegistry.get("glm").orElseThrow();
        Map<String, Object> payload = new LinkedHashMap<>();
        PayloadTranslator.TranslationResult r = PayloadTranslator.apply(payload,
                new LlmParams(null, null, null, "on", "medium", null, null), spec, "glm-5.3");
        assertEquals("medium", ((Map<?, ?>) r.payload().get("thinking")).get("reasoning_effort"));
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("档位"));
        // glm-5.2 medium 在七档内 → 不告警
        Map<String, Object> payload2 = new LinkedHashMap<>();
        PayloadTranslator.TranslationResult r2 = PayloadTranslator.apply(payload2,
                new LlmParams(null, null, null, "on", "medium", null, null), spec, "glm-5.2");
        assertTrue(r2.warnings().isEmpty());
    }

    @Test
    void deepseekSamplingIneffectiveWhenThinking_warns() {
        // DeepSeek V4 思考模式 temp/top_p 静默无效：照发但告警（temp+top_p 各一条）
        ApiFormatSpec spec = ApiFormatRegistry.get("deepseek").orElseThrow();
        Map<String, Object> payload = new LinkedHashMap<>();
        PayloadTranslator.TranslationResult r = PayloadTranslator.apply(payload,
                new LlmParams(0.7, 0.9, null, "on", null, null, null), spec, "deepseek-v4-pro");
        assertEquals(0.7, r.payload().get("temperature"));
        assertEquals(0.9, r.payload().get("top_p"));
        assertEquals(2, r.warnings().size());
        // off（思考关闭、采样生效）不告警
        Map<String, Object> payload2 = new LinkedHashMap<>();
        PayloadTranslator.TranslationResult r2 = PayloadTranslator.apply(payload2,
                new LlmParams(0.7, 0.9, null, "off", null, null, null), spec, "deepseek-v4-pro");
        assertTrue(r2.warnings().isEmpty());
    }
}
