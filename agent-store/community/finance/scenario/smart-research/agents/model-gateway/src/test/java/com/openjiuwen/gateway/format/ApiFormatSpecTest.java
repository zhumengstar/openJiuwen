/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 格式能力声明单测（批2：模型族特例数据化后锁行为，防静默回归）。
 * 覆盖：关思考能力（格式级 + 模型族特例含 qwq 前缀——漏了会从 false→true）、
 * effort 可选档、token 字段名特例。
 */
class ApiFormatSpecTest {
    // ── 关思考能力（supportsThinkingToggle）──
    @Test
    void deepseek_canToggleAnyModel() {
        assertTrue(ApiFormatRegistry.DEEPSEEK.supportsThinkingToggle("deepseek-v4-flash"));
        assertTrue(ApiFormatRegistry.DEEPSEEK.supportsThinkingToggle("deepseek-v4-pro"));
    }

    @Test
    void glm_modelFamily_cannotToggle() {
        // 恒开思考模型族：GLM-5.3 / 4.7 / 4.5V
        assertFalse(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-5.3"));
        assertFalse(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-5.3-flash"));
        assertFalse(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-4.7"));
        assertFalse(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-4.7x"));
        assertFalse(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-4.5v"));
        // 其余可关
        assertTrue(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-5.2"));
        assertTrue(ApiFormatRegistry.GLM.supportsThinkingToggle("glm-4.6"));
    }

    @Test
    void qwen_thinkingAndQwq_cannotToggle() {
        // 仅思考模式 *-thinking* 与 QwQ 关不掉（qwq 前缀必须在 noToggleModelPrefixes，防静默回归）
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3-235b-a22b-thinking-2507"));
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwq-32b"));
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("QwQ-32B"));   // 大小写宽容
        // qwen3.7-max 的两个仅思考快照关不掉（2026-09-10 核实；线上踩到 preview 关按钮可点后补表）
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-max-preview"));
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("Qwen3.7-Max-Preview"));   // 大小写宽容
        assertFalse(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-max-2026-05-17"));
        // 常规混合思考模型可关——qwen3.7-max 本尊与可关快照不被精确前缀误伤
        assertTrue(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-max"));
        assertTrue(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-max-2026-05-20"));
        assertTrue(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-max-2026-06-08"));
        assertTrue(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.8-max"));
        assertTrue(ApiFormatRegistry.QWEN.supportsThinkingToggle("qwen3.7-flash"));
    }

    @Test
    void doubao_thinkingTypeActivated_20260910() {
        // 豆包方言激活（2026-09-10 官方文档核实）：thinking.type 可关（Seed 1.6 三态）；
        // 思考专属模型（名字含 thinking，如 Doubao-1.5-thinking-pro）关不掉
        assertEquals(ApiFormatSpec.ThinkingParamStyle.THINKING_TYPE, ApiFormatRegistry.DOUBAO.thinkingStyle());
        assertTrue(ApiFormatRegistry.DOUBAO.supportsThinkingToggle("doubao-seed-1-6-250615"));
        assertTrue(ApiFormatRegistry.DOUBAO.supportsThinkingToggle("doubao-1-5-pro-32k-250115"));
        assertFalse(ApiFormatRegistry.DOUBAO.supportsThinkingToggle("doubao-1-5-thinking-pro-250228"));
        // 大小写宽容
        assertFalse(ApiFormatRegistry.DOUBAO.supportsThinkingToggle("Doubao-Seed-1.6-Thinking"));
        // 力度参数不接（depth 与 budget 互斥，仅 on/off）
        assertNull(ApiFormatRegistry.DOUBAO.effortParamPath());
        assertNull(ApiFormatRegistry.DOUBAO.budgetParamPath());
    }

    @Test
    void formatDefault_false_cannotToggleAny() {
        // 格式级声明关不掉：openai/generic 对任何模型名都不可关
        assertFalse(ApiFormatRegistry.OPENAI.supportsThinkingToggle("gpt-4o"));
        assertFalse(ApiFormatRegistry.GENERIC.supportsThinkingToggle("any-model"));
    }

    // ── effort 可选档（批2 UI 下拉数据源）──

    @Test
    void effortOptions_perFormat() {
        assertArrayEquals(new String[]{"low", "high", "max"}, ApiFormatRegistry.DEEPSEEK.effortOptions());
        assertArrayEquals(new String[]{"none", "minimal", "low", "medium", "high", "max"},
                ApiFormatRegistry.GLM.effortOptions());
        assertArrayEquals(new String[]{"none", "low", "medium", "high"}, ApiFormatRegistry.OPENAI.effortOptions());
        assertArrayEquals(new String[0], ApiFormatRegistry.QWEN.effortOptions());   // 无 effort（力度交 budget）
        assertArrayEquals(new String[0], ApiFormatRegistry.GENERIC.effortOptions());
    }

    @Test
    void effortOptions_modelFamilyOverride() {
        // GLM-5.3 档位收窄（2026-09-10 核实）：仅 low/high/max；5.3-FLASH 同前缀覆盖；5.2 回落格式级七档
        assertArrayEquals(new String[]{"low", "high", "max"}, ApiFormatRegistry.GLM.effortOptions("glm-5.3"));
        assertArrayEquals(new String[]{"low", "high", "max"}, ApiFormatRegistry.GLM.effortOptions("GLM-5.3-Flash"));
        assertArrayEquals(new String[]{"none", "minimal", "low", "medium", "high", "max"},
                ApiFormatRegistry.GLM.effortOptions("glm-5.2"));
        // 无模型族覆盖的格式回落格式级
        assertArrayEquals(new String[]{"low", "high", "max"},
                ApiFormatRegistry.DEEPSEEK.effortOptions("deepseek-v4-pro"));
    }

    @Test
    void samplingIneffectiveWhenThinking_deepseekOnly() {
        // DeepSeek V4 思考模式 temp/top_p 静默无效（2026-09-10 核实）；GLM/Qwen 无此限制
        assertTrue(ApiFormatRegistry.DEEPSEEK.isSamplingIneffectiveWhenThinking());
        assertFalse(ApiFormatRegistry.GLM.isSamplingIneffectiveWhenThinking());
        assertFalse(ApiFormatRegistry.QWEN.isSamplingIneffectiveWhenThinking());
        assertFalse(ApiFormatRegistry.GENERIC.isSamplingIneffectiveWhenThinking());
    }

    // ── token 字段名特例（数据化不破坏）──

    @Test
    void tokenField_openaiOSeries() {
        assertEquals("max_completion_tokens", ApiFormatRegistry.OPENAI.tokenField("o1-mini"));
        assertEquals("max_completion_tokens", ApiFormatRegistry.OPENAI.tokenField("gpt-5"));
        assertEquals("max_tokens", ApiFormatRegistry.OPENAI.tokenField("gpt-4o"));
        assertEquals("max_tokens", ApiFormatRegistry.GLM.tokenField("glm-5.2"));
    }

    // ── 展示名/思考形态（UI 下拉用）──

    @Test
    void registryAll_carriesUiFields() {
        // ALL 顺序即展示序（anthropic 待核实隐藏，不进 ALL）
        String[] ids = ApiFormatRegistry.ALL.stream().map(ApiFormatSpec::id).toArray(String[]::new);
        assertArrayEquals(new String[]{"deepseek", "glm", "qwen", "openai", "doubao", "generic"}, ids);
        assertEquals("GLM 方言", ApiFormatRegistry.GLM.displayName());
        assertEquals(ApiFormatSpec.ThinkingParamStyle.ENABLE_THINKING, ApiFormatRegistry.QWEN.thinkingStyle());
        assertTrue(ApiFormatRegistry.GLM.temperatureRange()[1] <= 1.0, "GLM 温度上限必须 ≤1（官方范围）");
        assertTrue(Arrays.stream(ApiFormatRegistry.GLM.temperatureRange()).allMatch(Double::isFinite));
    }

    // ── 方言运行时推导（批2 语义收敛：provider 列 = 协议层 openai，方言按 apiBase+模型名推导）──

    @Test
    void forModelConfig_openaiProtocol_derivesDialectByApiBase() {
        assertEquals("glm", ApiFormatRegistry.forModelConfig("openai", "https://" + ApiFormatDetector.DOMAIN_GLM
                + "/api/paas/v4", "glm-5.2").id());
        assertEquals("deepseek", ApiFormatRegistry.forModelConfig("openai", "https://"
                + ApiFormatDetector.DOMAIN_DEEPSEEK + "/v1", "deepseek-v4-flash").id());
        assertEquals("qwen", ApiFormatRegistry.forModelConfig("openai", "https://"
                + ApiFormatDetector.DOMAIN_SILICONFLOW + "/v1", "qwen3.8-max").id());
        assertEquals("doubao", ApiFormatRegistry.forModelConfig("openai", "https://"
                + ApiFormatDetector.DOMAIN_DOUBAO_ARK + "/api/v3", "doubao-pro-32k").id());
        assertEquals("openai", ApiFormatRegistry.forModelConfig("openai", "https://" + ApiFormatDetector.DOMAIN_OPENAI
                + "/v1", "gpt-4o").id());
    }

    @Test
    void forModelConfig_openaiProtocol_dialectFollowsEndpointNotModel() {
        // 方言跟端点不跟模型名：glm-5.2 走硅基流动端点 → 归 qwen 方言（enable_thinking）
        assertEquals("qwen", ApiFormatRegistry.forModelConfig("openai", "https://"
                + ApiFormatDetector.DOMAIN_SILICONFLOW + "/v1", "glm-5.2").id());
    }

    @Test
    void forModelConfig_openaiProtocol_modelNameFallback() {
        // apiBase 未知/空 → 模型名前缀兜底；完全未知 → openai（NONE 无扩展，与 generic 功能等价——不发未知参数）
        assertEquals("glm", ApiFormatRegistry.forModelConfig("openai", "", "glm-5.2").id());
        assertEquals("deepseek", ApiFormatRegistry.forModelConfig("openai", null, "deepseek-v4-pro").id());
        assertEquals("qwen", ApiFormatRegistry.forModelConfig("openai", "https://custom.example.com", "qwen3.7-max").id(
                ));
        assertEquals("openai", ApiFormatRegistry.forModelConfig("openai", "https://custom.example.com",
                "custom-model").id());
    }

    @Test
    void forModelConfig_anthropicProtocol_unsupportedFormat() {
        // anthropic 协议层 → ANTHROPIC 格式（NONE，网关原生协议不支持——UI 置灰不选）
        assertEquals("anthropic", ApiFormatRegistry.forModelConfig("anthropic", "https://"
                + ApiFormatDetector.DOMAIN_ANTHROPIC, "claude-3").id());
    }

    @Test
    void forModelConfig_explicitDialectLegacy_stillWins() {
        // 存量显式方言行（迁移器统一 openai 前的历史值）仍直接生效，兼容不回归
        assertEquals("glm", ApiFormatRegistry.forModelConfig("glm", "https://" + ApiFormatDetector.DOMAIN_GLM
                + "/api/paas/v4", "glm-5.2").id());
        assertEquals("qwen", ApiFormatRegistry.forModelConfig("qwen", "https://api.example.com/v1", "qwen3.8-max").id(
                ));
    }
}
