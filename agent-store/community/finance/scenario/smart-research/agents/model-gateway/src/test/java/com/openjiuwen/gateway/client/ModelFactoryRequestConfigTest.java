/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.gateway.format.ApiFormatDetector;
import com.openjiuwen.gateway.route.Route;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ModelFactory.requestConfig 注入单测（批3 step2）——直连路径此前丢弃 thinking/topP/extra
 * （用户配置 off 写作链仍思考，2026-09-10 线上实证）。锁定：
 * ①思考方言经 extraFields 注入（ENABLE_THINKING / THINKING_TYPE 两种形态）；
 * ②auto/未配置不发思考字段（对话链 auto 语义保持）；③topP 原生槽位装配并按格式钳制；
 * ④用户 extra 透传且不覆盖思考字段；⑤Route.withThinkingMode 仅替换思考槽位。
 */
class ModelFactoryRequestConfigTest {
    // ⚠️ 2026-10-21：两处 apiBase 曾被脱敏收敛成 `__YOUR_BASE_URL__` / `api.example.com`（均匹配不到任何
    // 厂商域根 → 一律探测成 generic），使本类 5 个用例恒失败。此处改由 ApiFormatDetector 的 DOMAIN_* 域根
    // 常量拼装（域名词表与该类源码同源，测试不内联真实域名）。
    private static final String QWEN_BASE = "https://" + ApiFormatDetector.DOMAIN_QWEN + "/compatible-mode/v1";
    private static final String BIGMODEL = "https://" + ApiFormatDetector.DOMAIN_GLM + "/api/paas/v4";

    /**
     * 最小 Route 工厂：provider=协议层 openai，方言按 apiBase+模型名推导（与线上一致）。 
     *
     * @param apiBase API基础。
     * @param model 模型。
     * @param thinkingMode 思考模式。
     * @return 返回路由的结果。
     */
    private static Route route(String apiBase, String model, String thinkingMode) {
        return new Route("openai", "__YOUR_API_KEY__", apiBase, model, 0.7, 8192, 120.0,
                null, thinkingMode, null, null, null);
    }

    @Test
    void qwen_off_injectsEnableThinkingFalse() {
        ModelRequestConfig cfg = ModelFactory.requestConfig(route(QWEN_BASE, "demo-model", "off"));
        assertEquals(Boolean.FALSE, cfg.getExtraFields().get("enable_thinking"));
    }

    @Test
    void qwen_auto_noThinkingFields() {
        ModelRequestConfig cfg = ModelFactory.requestConfig(route(QWEN_BASE, "demo-model", "auto"));
        assertFalse(cfg.getExtraFields().containsKey("enable_thinking"));
    }

    @Test
    void glm_off_injectsThinkingTypeDisabled() {
        ModelRequestConfig cfg = ModelFactory.requestConfig(route(BIGMODEL, "demo-model", "off"));
        Object v = cfg.getExtraFields().get("thinking");
        assertTrue(v instanceof Map);
        assertEquals("disabled", ((Map<?, ?>) v).get("type"));
    }

    @Test
    void glm_on_withEffort_injectsThinkingEnabledAndEffort() {
        Route r = new Route("openai", "__YOUR_API_KEY__", BIGMODEL, "demo-model",
                0.7, 8192, 120.0, null, "on", "max", null, null);
        ModelRequestConfig cfg = ModelFactory.requestConfig(r);
        Object v = cfg.getExtraFields().get("thinking");
        assertTrue(v instanceof Map);
        assertEquals("enabled", ((Map<?, ?>) v).get("type"));
        assertEquals("max", ((Map<?, ?>) v).get("reasoning_effort"));
    }

    @Test
    void glm53_on_mediumEffort_narrowedButInjected() {
        // 模型族 effort 档位收窄（medium 不在 low/high/max）：照发 + LOG.warn，锁字段注入正确
        Route r = new Route("openai", "__YOUR_API_KEY__", BIGMODEL, "demo-model-b",
                0.7, 8192, 120.0, null, "on", "medium", null, null);
        ModelRequestConfig cfg = ModelFactory.requestConfig(r);
        Object v = cfg.getExtraFields().get("thinking");
        assertTrue(v instanceof Map);
        assertEquals("enabled", ((Map<?, ?>) v).get("type"));
        assertEquals("medium", ((Map<?, ?>) v).get("reasoning_effort"));
    }

    @Test
    void topP_clampedToFormatRange() {
        // topP 原生槽位装配（此前一直空置）+ 格式 [0.01,1] 钳制
        Route r = new Route("openai", "__YOUR_API_KEY__", BIGMODEL, "demo-model",
                0.7, 8192, 120.0, 1.5, null, null, null, null);
        ModelRequestConfig cfg = ModelFactory.requestConfig(r);
        assertEquals(1.0, cfg.getTopP());
    }

    @Test
    void extra_passthrough_neverOverridesThinkingFields() {
        // extra 含同名键不覆盖思考字段；其余 extra 透传
        Route r = new Route("openai", "__YOUR_API_KEY__", QWEN_BASE, "demo-model",
                0.7, 8192, 120.0, null, "off", null, null, Map.of("do_sample", false, "enable_thinking", true));
        ModelRequestConfig cfg = ModelFactory.requestConfig(r);
        assertEquals(Boolean.FALSE, cfg.getExtraFields().get("enable_thinking"));
        assertEquals(Boolean.FALSE, cfg.getExtraFields().get("do_sample"));
    }

    @Test
    void route_withThinkingMode_copiesOtherSlots() {
        Route r = new Route("openai", "__YOUR_API_KEY__", QWEN_BASE, "demo-model",
                0.5, 100, 9.0, 0.9, "auto", "high", 4096, Map.of("k", "v"));
        Route w = r.withThinkingMode("off");
        assertEquals("off", w.thinkingMode());
        assertEquals(r.temperature(), w.temperature());
        assertEquals(r.maxTokens(), w.maxTokens());
        assertEquals(r.topP(), w.topP());
        assertEquals(r.thinkingEffort(), w.thinkingEffort());
        assertEquals(r.thinkingBudget(), w.thinkingBudget());
        assertEquals(r.extraParams(), w.extraParams());
        assertEquals(r.apiKey(), w.apiKey());
        assertEquals(r.apiBase(), w.apiBase());
    }
}
