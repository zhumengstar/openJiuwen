/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.wealthpilot.common.config.WealthpilotProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * application.yml 解析 + WealthpilotProperties 绑定的最小上下文测试。
 * 只加载 @EnableConfigurationProperties，不启动完整应用——无 DB / 网关 / SDK 依赖，
 * 离线可跑（env 未设置时全部走 yml 默认值）。
 * 关键防回归点：yml 里 JSON 模板/占位符写法一旦被 Spring 占位符解析破坏，上下文启动即失败。
 */
@SpringBootTest(classes = ApplicationYmlBindingTest.BindingOnlyApp.class)
class ApplicationYmlBindingTest {
    @Configuration
    @EnableConfigurationProperties(WealthpilotProperties.class)
    static class BindingOnlyApp {
    }

    @Autowired
    private WealthpilotProperties properties;

    @Autowired
    private Environment environment;

    @Test
    void llmSectionDefaults() {
        WealthpilotProperties.Llm llm = properties.getLlm();
        assertEquals("", llm.getBaseUrl());
        assertEquals("", llm.getToken());
        assertEquals("__YOUR_MODEL_ID__", llm.getModel());
        assertEquals("__YOUR_MODEL_ID__", llm.getImpressionModel());
        assertEquals(1024, llm.getThinkingBudget());
        assertEquals(8192, llm.getMaxTokens());
        assertEquals(120, llm.getTimeoutSeconds());
        assertEquals(1, llm.getMaxRetries());
    }

    @Test
    void thinkingTemplatesSurviveYmlPlaceholderBinding() {
        // yml 用 ${ENV:} 空默认 + 自定义 setter 保留 Java 字段默认模板：
        // 花括号 JSON 不能内联进 ${VAR:default}（首个 } 会截断占位符），此断言防回归。
        WealthpilotProperties.Llm llm = properties.getLlm();
        assertEquals("{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":\"{budget}\"}}",
                llm.getThinkingExtraFields());

        // Phase 2 网关协议 spike 实证：本网关模型"始终思考"，thinking.type=disabled → 400 code 1210；
        // 关思考等效方案为 OpenAI 风格 reasoning_effort=low（200，首字 ~1.7s）
        assertEquals("{\"reasoning_effort\":\"low\"}",
                llm.getNoThinkingExtraFields());
        assertFalse(llm.getThinkingExtraFields().contains("${"),
                "占位符必须是单花括号 {budget}，禁止 ${budget}（会被 Spring 提前解析）");
    }

    @Test
    void agentSectionDefaults() {
        WealthpilotProperties.Agent agent = properties.getAgent();
        assertEquals("skills", agent.getSkillsDir());
        assertEquals(12, agent.getMaxIterations());
        assertEquals("auto", agent.getHistoryInjection());
        assertEquals(200, agent.getAgentCacheMaxSize());
        assertEquals(2, agent.getAgentCacheIdleHours());
    }

    @Test
    void mcpSectionDefaults() {
        assertEquals("http://localhost:3101/mcp", properties.getMcp().getCustomerUrl());
        assertEquals("http://localhost:3102/mcp", properties.getMcp().getProductUrl());
    }

    @Test
    void frontendDistPathDefaultsToBlank() {
        String dist = properties.getFrontendDistPath();
        assertTrue(dist == null || dist.isBlank(),
                "未配置 WEALTHPILOT_FRONTEND_DIST 时必须为空（不得硬编码盘路径）");
    }

    @Test
    void corsCoversPatchForSessionUpdate() {
        WealthpilotProperties.Cors cors = properties.getCors();
        assertTrue(cors.getAllowedOrigins().contains("*"));
        assertTrue(cors.getAllowedMethods().contains("PATCH"), "前端 PATCH /api/sessions/{id} 需要");
        assertTrue(cors.getAllowedHeaders().contains("*"));
        assertFalse(cors.isAllowCredentials());
        assertEquals(3600, cors.getMaxAge());
    }

    @Test
    void infrastructureKeysPresent() {
        // SSE 长流：MVC async 超时关闭
        assertEquals("-1", environment.getProperty("spring.mvc.async.request-timeout"));

        // SQLite 并发治理：驱动级 PRAGMA（不用 connection-init-sql——sqlite-jdbc 多语句只执行第一条，见 SqlitePragmaInitTest）
        assertEquals("WAL", environment.getProperty("spring.datasource.hikari.data-source-properties.journal_mode"));
        assertEquals("5000", environment.getProperty("spring.datasource.hikari.data-source-properties.busy_timeout"));
        assertEquals("NORMAL", environment.getProperty("spring.datasource.hikari.data-source-properties.synchronous"));
    }
}
