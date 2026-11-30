/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.store.McpServerAdminStore;
import com.wealthpilot.domain.store.ModelAdminStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 首启 seed（移植自 Python backend/app/main.py 的 _seed_mcp_servers / _seed_models）：
 * mcp_servers 表空则恒 seed 两条（URL 读 wealthpilot.mcp.*，env 可覆盖）；
 * models 表空且 wealthpilot.llm.base-url 非空才 seed 两条（名称/角色对齐 Python：
 * 主对话模型/main、初印象模型/impression；base-url 未配则留空，用户在管理页完成首次配置）。
 * 配置来源统一走 WealthpilotProperties（不再 System.getenv 直读）。
 *
 * @since 0.1.0
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StartupDataSeeder implements CommandLineRunner {
    private final McpServerAdminStore mcpServerAdminStore;
    private final ModelAdminStore modelAdminStore;
    private final WealthpilotProperties properties;

    /**
     * run.
     *
     * @param args args
     */
    @Override
    public void run(String... args) {
        seedMcpServers();
        seedModels();
    }

    /**
     * 对齐 Python main.py _seed_mcp_servers：表空恒 seed 两条（wealth-assistant-customer / wealth-assistant-product）
     */
    private void seedMcpServers() {
        if (!mcpServerAdminStore.listMcpServers().isEmpty()) {
            return;
        }
        WealthpilotProperties.Mcp mcp = properties.getMcp();
        McpServer customerServer = mcpServerAdminStore.addMcpServer(
                "wealth-assistant-customer", mcp.getCustomerUrl(), true, "");
        McpServer productServer = mcpServerAdminStore.addMcpServer(
                "wealth-assistant-product", mcp.getProductUrl(), true, "");
        log.info("Seeded MCP servers: customer={}, product={}", customerServer.getId(), productServer.getId());
    }

    /**
     * 对齐 Python main.py _seed_models：仅 base-url 非空才 seed；模型名空回落 Python 同款默认值
     */
    private void seedModels() {
        if (!modelAdminStore.listModels().isEmpty()) {
            return;
        }
        WealthpilotProperties.Llm llm = properties.getLlm();
        String baseUrl = llm.getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            log.warn("wealthpilot.llm.base-url not set, skipping model seed");
            return;
        }
        String token = llm.getToken() == null ? "" : llm.getToken();
        ModelConfig main = modelAdminStore.addModel("主对话模型", baseUrl,
                firstNonBlank(llm.getModel(), "glm-5.3"), token,
                "main", llm.getThinkingBudget(), llm.getMaxTokens(), true);
        ModelConfig impression = modelAdminStore.addModel("初印象模型", baseUrl,
                firstNonBlank(llm.getImpressionModel(), "deepseek-v4-flash"), token,
                "impression", llm.getThinkingBudget(), llm.getMaxTokens(), true);
        log.info("Seeded models: main={}, impression={}", main.getId(), impression.getId());
    }

    /**
     * 对齐 Python eff() 的 "or default" 语义：空白值回落默认
     *
     * @param value value
     * @param fallback fallback
     * @return result
     */
    private static String firstNonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
