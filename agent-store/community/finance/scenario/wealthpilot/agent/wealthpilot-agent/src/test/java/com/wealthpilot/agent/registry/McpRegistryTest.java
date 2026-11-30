/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.repository.McpServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * McpRegistry 单测（mock repo，不触 Runner.resourceMgr / 网络）：
 * enabled 过滤、serverId revision 形态、authHeaders 注入、表空回落 properties 两条、
 * url/token 变更 → revision 变更（修复 Python 同 id 改 URL 旧连接不更新的缺陷）。
 */
class McpRegistryTest {
    private McpServerRepository repository;
    private WealthpilotProperties properties;
    private McpRegistry registry;

    @BeforeEach
    void setUp() {
        repository = mock(McpServerRepository.class);
        properties = new WealthpilotProperties();
        registry = new McpRegistry(repository, properties);
    }

    private static McpServer row(int id, String name, String url, boolean enabled, String apiToken) {
        McpServer row = new McpServer();
        row.setId(id);
        row.setName(name);
        row.setUrl(url);
        row.setEnabled(enabled);
        row.setApiToken(apiToken);
        return row;
    }

    @Test
    void enabledRowsBecomeConfigsWithRevisionAndAuthHeaders() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "wealth-assistant-customer", "http://localhost:3101/mcp", true, ""),
                row(2, "wealth-assistant-product", "http://localhost:3102/mcp", true, "secret-token"),
                row(3, "disabled-one", "http://localhost:3103/mcp", false, "")));

        List<McpServerConfig> configs = registry.configs();

        assertEquals(2, configs.size(), "disabled 行被过滤");
        McpServerConfig first = configs.get(0);
        assertTrue(first.getServerId().matches("mcp-1-r[0-9a-f]{8}"), "serverId=mcp-{id}-r{8位hex}: " + first.getServerId());
        assertEquals("wealth-assistant-customer", first.getServerName());
        assertEquals("http://localhost:3101/mcp", first.getServerPath());
        assertEquals("streamable-http", first.getClientType());

        // SDK 0.1.15 规避：Accept 头恒注入（无它 FastMCP 回 406）；api_token 空 → 无 Authorization
        assertEquals("application/json, text/event-stream",
                first.getAuthHeaders().get("Accept"));
        assertFalse(first.getAuthHeaders().containsKey("Authorization"),
                "api_token 空 → 不注入 Authorization");

        // SDK 0.1.15 规避之二：注入 HTTP/1.1 客户端（默认 HTTP_2 的 h2c upgrade 会破坏
        // 明文 http 的 POST body → uvicorn 400 parse error → 注册失败 reason 为空串）
        Object injected = first.getParams().get("_ojw_http_client");
        HttpClient injectedClient = assertInstanceOf(HttpClient.class, injected, "params 注入 JDK HttpClient");
        assertEquals(HttpClient.Version.HTTP_1_1, injectedClient.version());

        McpServerConfig second = configs.get(1);
        assertTrue(second.getServerId().matches("mcp-2-r[0-9a-f]{8}"));
        assertEquals("Bearer secret-token", second.getAuthHeaders().get("Authorization"));
        assertEquals("application/json, text/event-stream", second.getAuthHeaders().get("Accept"));
    }

    @Test
    void emptyTableFallsBackToPropertiesTwoConfigs() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of());
        properties.getMcp().setCustomerUrl("http://customer.example/mcp");
        properties.getMcp().setProductUrl("http://product.example/mcp");

        List<McpServerConfig> configs = registry.configs();

        // Python runtime.py _load_mcp_configs 兜底：serverId 字面量 wealth-customer / wealth-product
        assertEquals(2, configs.size());
        assertEquals("wealth-customer", configs.get(0).getServerId());
        assertEquals("wealth-assistant-customer", configs.get(0).getServerName());
        assertEquals("http://customer.example/mcp", configs.get(0).getServerPath());
        assertEquals("streamable-http", configs.get(0).getClientType());

        // 回落路径同样注入 HTTP/1.1 客户端与 Accept 头（SDK 0.1.15 两处规避不分路径）
        assertInstanceOf(HttpClient.class, configs.get(0).getParams().get("_ojw_http_client"));
        assertEquals("application/json, text/event-stream",
                configs.get(0).getAuthHeaders().get("Accept"));
        assertEquals("wealth-product", configs.get(1).getServerId());
        assertEquals("wealth-assistant-product", configs.get(1).getServerName());
        assertEquals("http://product.example/mcp", configs.get(1).getServerPath());
    }

    @Test
    void allDisabledRowsAlsoFallBackToProperties() {
        // Python：rows = [r for r in list if r["enabled"]] → 空 → 回落 env 两条
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "only-one", "http://localhost:3101/mcp", false, "")));
        assertEquals(List.of("wealth-customer", "wealth-product"),
                registry.configs().stream().map(McpServerConfig::getServerId).toList());
    }

    @Test
    void revisionChangesWhenUrlOrTokenChanges() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(7, "svc", "http://a/mcp", true, "tok")));
        String original = registry.configs().get(0).getServerId();

        // 同 id 改 URL → 新 revision（修复 Python 固定 serverId 导致旧连接不更新的缺陷）
        registry.reload();
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(7, "svc", "http://b/mcp", true, "tok")));
        registry.reload();
        String afterUrlChange = registry.configs().get(0).getServerId();
        assertNotEquals(original, afterUrlChange);
        assertEquals("mcp-7", McpRegistry.baseId(afterUrlChange));

        // 同 id 改 token → 新 revision
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(7, "svc", "http://b/mcp", true, "tok2")));
        registry.reload();
        assertNotEquals(afterUrlChange, registry.configs().get(0).getServerId());

        // 内容不变 → revision 稳定（幂等注册的前提）
        registry.reload();
        String stable = registry.configs().get(0).getServerId();
        registry.reload();
        assertEquals(stable, registry.configs().get(0).getServerId());
    }

    @Test
    void snapshotIsLazilyLoadedOnceAndRebuiltOnReload() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of());

        registry.configs();
        registry.configs();
        verify(repository, times(1)).findByOrderByIdAsc();

        registry.reload();
        verify(repository, times(2)).findByOrderByIdAsc();
    }

    @Test
    void baseIdAndShortHashHelpers() {
        assertEquals("mcp-12", McpRegistry.baseId("mcp-12-r0123abcd"));
        assertEquals("wealth-customer", McpRegistry.baseId("wealth-customer"));

        String hash = McpRegistry.shortHash("http://a/mcp|tok");
        assertEquals(8, hash.length());
        assertTrue(hash.matches("[0-9a-f]{8}"));
        assertEquals(hash, McpRegistry.shortHash("http://a/mcp|tok"), "内容寻址：同输入同 hash");
        assertNotEquals(hash, McpRegistry.shortHash("http://a/mcp|tok2"));
    }

    // ---------- 注册失败熔断（回归·发现5） ----------

    @Test
    void registrationFailure_entersCooldown() {
        org.junit.jupiter.api.Assertions.assertFalse(registry.inFailureCooldown(), "初始无熔断");
        registry.noteRegistrationFailure();
        assertTrue(registry.inFailureCooldown(), "失败后进入冷却窗口");
    }

    @Test
    void nonForceEnsureRegistered_skipsInsideCooldownWithoutTouchingNetwork() {
        // 发现5：MCP 不可达时，会话构建路径（force=false）不得每次都在 30s 网络 join 上
        // 车队式阻塞——冷却窗口内直接跳过（不触 Runner.resourceMgr、不查库、立即返回）
        registry.noteRegistrationFailure();

        long start = System.nanoTime();
        registry.ensureRegistered(false); // 不抛异常、不阻塞即通过
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMillis < 1000L, "冷却窗口内必须立即返回，实际 " + elapsedMillis + "ms");
        verify(repository, times(0)).findByOrderByIdAsc();
    }
}
