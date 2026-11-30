/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 接口格式探测单测：apiBase 为主、模型名为辅（方言跟端点走的实测结论）。
 *
 * <p>用例里的 apiBase 由 {@link ApiFormatDetector} 的 {@code DOMAIN_*} 域根常量拼装
 * （域名词表与该类源码同源，测试不内联真实域名）；模型名沿用脱敏命名但保留<b>判别前缀</b>——
 * 脱敏曾把全部 apiBase 收敛成同一个 {@code __YOUR_BASE_URL__}、模型名收敛成 {@code demo-model-a}
 * （丢前缀），使本测试在逻辑上不可能通过（同一输入断言四种输出），2026-10-21 修复。
 */
class ApiFormatDetectorTest {
    @Test
    void detectByApiBase() {
        assertEquals("glm", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_GLM + "/api/paas/v4", null));
        assertEquals("glm", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_GLM + "/api/paas/v4",
                "demo-model-a"));
        assertEquals("deepseek", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_DEEPSEEK + "/v1",
                "any"));
        assertEquals("doubao", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_DOUBAO_ARK + "/api/v3",
                null));
        assertEquals("doubao", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_DOUBAO_GW + "/v1", null));
        assertEquals("openai", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_OPENAI + "/v1",
                "demo-model-a"));
        // 示例平台：thinking 开关=根级 enable_thinking → qwen 格式。
        // 域名优先于模型名兜底：同类推理模型走该端点也必须归 qwen（否则关不掉思考）。
        assertEquals("qwen", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_QWEN
                + "/compatible-mode/v1", null));
        assertEquals("qwen", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_QWEN
                + "/compatible-mode/v1", "demo-model-a"));
        assertEquals("qwen", ApiFormatDetector.detect("https://" + ApiFormatDetector.DOMAIN_SILICONFLOW + "/v1",
                "deepseek-demo-b"));
    }

    @Test
    void detectByModelFallback() {
        assertEquals("glm", ApiFormatDetector.detect("", "glm-demo-a"));
        assertEquals("deepseek", ApiFormatDetector.detect(null, "deepseek-demo-a"));
        assertEquals("qwen", ApiFormatDetector.detect("", "qwen-demo-a"));
        assertEquals("qwen", ApiFormatDetector.detect(null, "qwq-demo-b"));
        assertEquals("doubao", ApiFormatDetector.detect(null, "doubao-demo-a"));
    }

    @Test
    void detectGenericFallback() {
        assertEquals("generic", ApiFormatDetector.detect("https://llm.example.com/v1", "demo-model"));
        assertEquals("generic", ApiFormatDetector.detect(null, null));
    }
}
