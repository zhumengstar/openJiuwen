/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wealthpilot.WealthPilotApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * boot 模块真实 Web 装配冒烟（发现2 回归）：以完整 {@link WealthPilotApplication} 上下文 +
 * RANDOM_PORT 真实 HTTP 验证 WebMvcConfig 装配的净行为——这些此前零覆盖
 * （controller 契约测试全用 standaloneSetup，不含拦截器/CORS/Seeder）：
 *
 * <ol>
 * <li>AuthInterceptor 注册范围：/api/** 无 token → 401 {detail:未授权}；/api/health 放行 → 200；</li>
 * <li>CORS 预检同样经过 AuthInterceptor（发现1 回归，spring-webmvc 6.1.6 字节码实证
 * 预检链保留全部拦截器）：无 token 预检 → 401（净效果与 Python auth 外层于 CORS 一致）；
 * 带 token 预检 → 200 + Access-Control-Allow-* 头（CORS 配置生效）；</li>
 * <li>StartupDataSeeder：mcp_servers 恒 seed 两条；models 在 llm.base-url 非空时 seed
 * （对齐 Python main.py _seed_mcp_servers/_seed_models）；</li>
 * <li>SpaFallbackController：frontend-dist-path 未配置 → 前端路由 404（非 /api 路径不鉴权）。</li>
 * </ol>
 *
 * <p>离线可跑：SQLite 用临时文件；MCP URL 指向已关闭端口，启动 warmUp 快速失败仅告警
 * （AgentRuntimeConfig.warmUpOnReady 容错）；LLM base-url 为哑值（模型仅 seed 落库，
 * 本测试不触发任何 chat/ping 网络调用）。token 为测试专用假值，非真实凭证。</p>
 */
@SpringBootTest(classes = WealthPilotApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebWiringSmokeTest {
    /**
     * 测试专用假值（非任何真实凭证）
     */
    private static final String TEST_AUTH_VALUE = "smoke-test-fixed-value";

    private static final Path DB_DIR;
    private static final int CLOSED_PORT;

    static {
        try {
            DB_DIR = Files.createTempDirectory("wp-boot-smoke");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try (ServerSocket s = new ServerSocket(0)) {
            CLOSED_PORT = s.getLocalPort(); // 取一个刚释放的端口：loopback 连接立即 refused
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("wealthpilot.db-path",
                () -> DB_DIR.resolve("smoke.db").toString().replace('\\', '/'));
        registry.add("wealthpilot.api-token", () -> TEST_AUTH_VALUE);

        // dist 显式置空：即使 env 设了 WEALTHPILOT_FRONTEND_DIST 也保证 SPA fallback 走 404 分支
        registry.add("wealthpilot.frontend-dist-path", () -> "");

        // 哑 LLM 配置：非空 base-url 使 StartupDataSeeder seed models（仅落库，不发起网络调用）
        registry.add("wealthpilot.llm.base-url", () -> "http://127.0.0.1:" + CLOSED_PORT + "/v1");
        registry.add("wealthpilot.llm.token", () -> "not-a-real-token");

        // MCP 指向已关闭端口：warmUp 注册快速失败，仅告警不阻塞启动
        registry.add("wealthpilot.mcp.customer-url", () -> "http://127.0.0.1:" + CLOSED_PORT + "/mcp");
        registry.add("wealthpilot.mcp.product-url", () -> "http://127.0.0.1:" + CLOSED_PORT + "/mcp");
    }

    @AfterAll
    static void cleanupDb() {
        // 上下文缓存可能仍持有 SQLite 文件句柄，Windows 下删除可能失败——best-effort
        for (String suffix : List.of("", "-wal", "-shm")) {
            try {
                Files.deleteIfExists(DB_DIR.resolve("smoke.db" + suffix));
            } catch (IOException ignore) {
                // 临时目录由 OS 回收
            }
        }
        try {
            Files.deleteIfExists(DB_DIR);
        } catch (IOException ignore) {
            // 同上
        }
    }

    @Autowired
    private TestRestTemplate rest;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ---------- 1. AuthInterceptor 注册范围 ----------

    @Test
    void healthIsOpenWithoutToken() {
        ResponseEntity<String> r = rest.getForEntity("/api/health", String.class);
        assertThat(r.getStatusCode().value()).as("/api/health 必须免鉴权（前端探活）").isEqualTo(200);
        assertThat(r.getBody()).contains("ok");
    }

    @Test
    void apiWithoutTokenIs401WithFastApiStyleBody() {
        ResponseEntity<byte[]> r = rest.getForEntity("/api/customers", byte[].class);
        assertThat(r.getStatusCode().value())
                .as("拦截器必须注册在 /api/**（addInterceptors 被删/路径写错 → 此处裸奔 200/500）")
                .isEqualTo(401);
        String body = new String(r.getBody() == null ? new byte[0] : r.getBody(), StandardCharsets.UTF_8);
        assertThat(body).as("401 体为 FastAPI 风格 {detail:未授权}").contains("detail").contains("未授权");
    }

    @Test
    void apiWithConfiguredTokenPassesInterceptor() {
        ResponseEntity<String> r = rest.exchange("/api/admin/model", HttpMethod.GET,
                new HttpEntity<>(bearer()), String.class);
        assertThat(r.getStatusCode().value())
                .as("正确 token 必须放行（excludePathPatterns 误扩到 /api/** → 此处 401）")
                .isEqualTo(200);
    }

    // ---------- 2. CORS 预检与 AuthInterceptor 的真实交互（发现1 回归） ----------

    @Test
    void corsPreflightWithoutTokenIs401LikePythonBaseline() {
        // spring-webmvc 6.1.6：预检链 = [PreFlightHandler, AuthInterceptor...]，拦截器全数保留。
        // 浏览器预检不带 Authorization → 401 覆盖 200，净效果与 Python（auth middleware 包在
        // CORSMiddleware 外层）一致。此断言锁定该真实行为；若未来显式放行 OPTIONS，此测试须同步更新。
        ResponseEntity<String> r = rest.exchange("/api/customers", HttpMethod.OPTIONS,
                new HttpEntity<>(preflightHeaders()), String.class);
        assertThat(r.getStatusCode().value())
                .as("预检 OPTIONS 同样经过 AuthInterceptor（无 token → 401，与 Python 基线一致）")
                .isEqualTo(401);
    }

    @Test
    void corsPreflightWithTokenGetsCorsHeaders() {
        HttpHeaders headers = preflightHeaders();
        headers.setBearerAuth(TEST_AUTH_VALUE);
        ResponseEntity<String> r = rest.exchange("/api/customers", HttpMethod.OPTIONS,
                new HttpEntity<>(headers), String.class);
        assertThat(r.getStatusCode().value()).as("合法预检（带 token 过鉴权）应 200").isEqualTo(200);
        assertThat(r.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                .as("CORS 配置必须生效（allowed-origins 默认 *）").isEqualTo("*");
        assertThat(r.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS))
                .as("预检响应须允许 GET").contains("GET");
    }

    // ---------- 3. StartupDataSeeder（对齐 Python main.py 种子） ----------

    @Test
    void startupSeederSeedsMcpServers() throws Exception {
        Map<String, Object> m = getJsonWithToken("/api/admin/mcp");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> servers = (List<Map<String, Object>>) m.get("servers");
        assertThat(servers).as("mcp_servers 表空 → 首启恒 seed 两条").isNotNull().hasSizeGreaterThanOrEqualTo(2);
        assertThat(servers).extracting(s -> String.valueOf(s.get("name")))
                .contains("wealth-assistant-customer", "wealth-assistant-product");
    }

    @Test
    void startupSeederSeedsModelsWhenBaseUrlConfigured() throws Exception {
        Map<String, Object> m = getJsonWithToken("/api/admin/model");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) m.get("models");
        assertThat(models).as("llm.base-url 非空 → 首启 seed 模型（管理页不空）").isNotNull().isNotEmpty();
    }

    // ---------- 4. SPA fallback ----------

    @Test
    void spaRouteIs404AndUnauthenticatedWhenDistNotConfigured() {
        // 非 /api 路径不进拦截器；frontend-dist-path 为空 → SpaFallbackController 404
        ResponseEntity<String> r = rest.getForEntity("/login", String.class);
        assertThat(r.getStatusCode().value())
                .as("dist 未配置时前端路由必须 404（不得硬编码盘路径兜底）").isEqualTo(404);
    }

    // ---------- helpers ----------

    private static HttpHeaders bearer() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TEST_AUTH_VALUE);
        return headers;
    }

    private static HttpHeaders preflightHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ORIGIN, "http://localhost:3000");
        headers.set(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        return headers;
    }

    private Map<String, Object> getJsonWithToken(String path) throws Exception {
        ResponseEntity<byte[]> r = rest.exchange(path, HttpMethod.GET, new HttpEntity<>(bearer()), byte[].class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> m = MAPPER.readValue(
                new String(r.getBody() == null ? new byte[0] : r.getBody(), StandardCharsets.UTF_8), Map.class);
        return m;
    }
}
