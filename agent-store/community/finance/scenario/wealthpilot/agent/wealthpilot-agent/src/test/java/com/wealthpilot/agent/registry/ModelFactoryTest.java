/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.llm.Model;
import com.wealthpilot.common.config.WealthpilotProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ModelFactory 单测：{budget} 模板替换、maxTokens 守卫抬升、noThinking 模板、
 * 非法 JSON 容错、baseUrl /compatible 归一化（网关协议 spike 结论，2026-09-07）。
 * 全程离线：Model 构造只创建 HTTP client 对象，不发起网络连接。
 */
class ModelFactoryTest {
    private WealthpilotProperties properties;
    private ModelFactory factory;

    @BeforeEach
    void setUp() {
        properties = new WealthpilotProperties();
        factory = new ModelFactory(properties);
    }

    @Test
    void thinkingTemplateBudgetReplacedIntoRequestConfig() {
        Model model = factory.build("https://gw.example.com/compatible", "tok", "glm-5.3",
                1024, 8192, true);

        // extraFields 落在 ModelRequestConfig（SDK BaseModelClient 平铺进请求体顶层，javap 实证）
        Map<String, Object> extra = model.getModelConfig().getExtraFields();
        assertNotNull(extra);
        @SuppressWarnings("unchecked")
        Map<String, Object> thinking = (Map<String, Object>) extra.get("thinking");
        assertNotNull(thinking, "默认模板应产出顶层 thinking 键");
        assertEquals("enabled", thinking.get("type"));

        // 模板占位符带引号 → 替换后为 JSON 字符串；spike 实证网关数值/字符串均接受
        assertEquals("1024", String.valueOf(thinking.get("budget_tokens")));

        assertEquals(8192, model.getModelConfig().getMaxTokens(), "8192 >= 1024+2048，守卫不抬升");
        assertEquals("glm-5.3", model.getModelConfig().getModelName());
        assertEquals("tok", model.getModelClientConfig().getApiKey());
    }

    @Test
    void maxTokensGuardRaisesWhenBelowBudgetPlus2048() {
        // Python llm_patch.GLMGatewayClient：max_tokens < budget+2048 时抬升（协议要求正文余量）
        Model model = factory.build("https://gw", "tok", "glm-5.3", 4096, 2048, true);
        assertEquals(4096 + 2048, model.getModelConfig().getMaxTokens());
    }

    @Test
    void maxTokensGuardNotAppliedWhenThinkingOff() {
        Model model = factory.build("https://gw", "tok", "deepseek-v4-flash", 4096, 2048, false);
        assertEquals(2048, model.getModelConfig().getMaxTokens(), "关思考不抬升");
    }

    @Test
    void noThinkingTemplateUsedWhenThinkingOff() {
        Model model = factory.build("https://gw", "tok", "deepseek-v4-flash", 1024, 2048, false);
        Map<String, Object> extra = model.getModelConfig().getExtraFields();
        assertNotNull(extra);

        // spike 实证默认模板：reasoning_effort=low（thinking.type=disabled 会被网关 400 拒绝）
        assertEquals("low", extra.get("reasoning_effort"));
        assertFalse(extra.containsKey("thinking"));
    }

    @Test
    void invalidExtraFieldsTemplateToleratedWithoutCrash() {
        properties.getLlm().setThinkingExtraFields("{not-valid-json");
        Model model = factory.build("https://gw", "tok", "glm-5.3", 1024, 8192, true);
        Map<String, Object> extra = model.getModelConfig().getExtraFields();
        assertTrue(extra == null || extra.isEmpty(), "非法模板 → 忽略 extraFields，不崩");
        assertEquals(8192, model.getModelConfig().getMaxTokens(), "守卫不受模板影响");
    }

    @Test
    void parseExtraFieldsHandlesBlankAndNonObjectTemplates() {
        assertTrue(ModelFactory.parseExtraFields(null, 1024).isEmpty());
        assertTrue(ModelFactory.parseExtraFields("   ", 1024).isEmpty());
        assertTrue(ModelFactory.parseExtraFields("[1,2]", 1024).isEmpty(), "非对象 JSON 同样容错为空");
        Map<String, Object> parsed = ModelFactory.parseExtraFields(
                "{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":\"{budget}\"}}", 2048).orElseThrow();
        assertNotNull(parsed);
        @SuppressWarnings("unchecked")
        Map<String, Object> thinking = (Map<String, Object>) parsed.get("thinking");
        assertEquals("2048", String.valueOf(thinking.get("budget_tokens")));
    }

    @Test
    void normalizeBaseUrlStripsTrailingCompatibleSegment() {
        // spike 实证：volceapi 网关 {root}/compatible/* 是 Anthropic 路由（SDK OpenAI 解析必失败），
        // 根路径才是 OpenAI 协议路由；.env 与 Python 共用带 /compatible 后缀的值
        assertEquals("https://gw", ModelFactory.normalizeBaseUrl("https://gw/compatible"));
        assertEquals("https://gw", ModelFactory.normalizeBaseUrl("https://gw/compatible/"));
        assertEquals("https://gw", ModelFactory.normalizeBaseUrl("https://gw"));
        assertEquals("https://gw", ModelFactory.normalizeBaseUrl("  https://gw  "));
        assertEquals("https://gw/v1", ModelFactory.normalizeBaseUrl("https://gw/v1/"));

        // 中间段不误剥
        assertEquals("https://gw/compatible/v1", ModelFactory.normalizeBaseUrl("https://gw/compatible/v1"));
        assertEquals("", ModelFactory.normalizeBaseUrl(null));
    }

    @Test
    void buildNormalizesApiBaseOnClientConfig() {
        Model model = factory.build("https://gw.example.com/compatible/", "tok", "glm-5.3",
                1024, 8192, true);
        assertEquals("https://gw.example.com", model.getModelClientConfig().getApiBase());
    }
}
