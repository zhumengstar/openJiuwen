/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.da.toolcontext.DaServiceTools;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DaDeploymentCheck 单元测试：服务化工具地址与探活、工作区与数据目录是否同一份、告警文字。
 *
 * @since 0.1.3
 */
class DaDeploymentCheckTest {
    @TempDir
    Path tempDir;

    @Test
    void toolServices_blankAddressNotConfigured_otherwiseByProbe() {
        List<McpServerConfig> services = List.of(service("knowledge-service", ""),
                service("tool-platform", "http://tool-platform-main:8080"), service("other", "http://down:1"));

        Map<String, String> states = DaDeploymentCheck.toolServices(services,
                url -> url.contains("tool-platform") ? "up" : DaDeploymentCheck.UNREACHABLE);

        assertThat(states).containsExactly(Map.entry("knowledge-service", "not_configured"),
                Map.entry("tool-platform", "up"), Map.entry("other", "unreachable"));
        assertThat(states.values()).doesNotContain("down");
        // 还没探过：配了地址的记为 probing，没配的照样 not_configured（不用发请求）
        assertThat(DaDeploymentCheck.toolServices(services, url -> DaDeploymentCheck.PROBING)).containsExactly(
                Map.entry("knowledge-service", "not_configured"), Map.entry("tool-platform", "probing"),
                Map.entry("other", "probing"));
    }

    @Test
    void probeHealthz_2xxUp_elseDown() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok/healthz", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThat(DaDeploymentCheck.probeHealthz(base + "/ok/")).isTrue();
            assertThat(DaDeploymentCheck.probeHealthz(base + "/missing")).isFalse();
            assertThat(DaDeploymentCheck.probeHealthz("http://no-such-host.invalid:8082")).isFalse();
            assertThat(DaDeploymentCheck.probeHealthz("not a url")).isFalse();
            assertThat(DaDeploymentCheck.probedState(base + "/ok")).isEqualTo("up");
            assertThat(DaDeploymentCheck.probedState(base + "/missing")).isEqualTo("unreachable");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dataDir_workspaceMustBeSessionsUnderDataDir() throws IOException {
        Path data = Files.createDirectories(tempDir.resolve("data"));
        String sessions = data.resolve("sessions").toString();

        assertThat(DaDeploymentCheck.dataDir(sessions, data.toString())).isEqualTo("up");
        assertThat(DaDeploymentCheck.dataDir(data.resolve("sessions/").toString(), data + "/")).isEqualTo("up");
        // DA_DATA_DIR 写成 TS 后端 DATA_DIR 下的子目录（如 /app/data/da）：媒体目录对不上
        assertThat(DaDeploymentCheck.dataDir(sessions, data.resolve("da").toString())).isEqualTo("missing");
        Files.createDirectories(data.resolve("da"));
        assertThat(DaDeploymentCheck.dataDir(sessions, data.resolve("da").toString())).isEqualTo("mismatch");
        assertThat(DaDeploymentCheck.dataDir("", data.toString())).isEqualTo("not_configured");
        assertThat(DaDeploymentCheck.dataDir(sessions, null)).isEqualTo("not_configured");
    }

    @Test
    void advice_onlyForProblems() {
        assertThat(DaDeploymentCheck.advice("tool-platform", "up")).isEmpty();
        assertThat(DaDeploymentCheck.advice("tool-platform", "probing")).isEmpty();
        assertThat(DaDeploymentCheck.advice("tool-platform", "unreachable")).contains("da-platform-shared");
        assertThat(DaDeploymentCheck.advice("knowledge-service", "not_configured")).contains("not mounted");
        assertThat(DaDeploymentCheck.advice("dataDir", "not_configured")).contains("DATA_DIR/sessions");
        assertThat(DaDeploymentCheck.advice("dataDir", "mismatch")).contains("DA_DATA_DIR/sessions");
    }

    private static McpServerConfig service(String name, String baseUrl) {
        Map<String, Object> params = new HashMap<>();
        params.put(DaServiceTools.PARAM_BASE_URL, baseUrl);
        return McpServerConfig.builder().serverId(name).serverName(name).serverPath("unused.json")
                .clientType("openapi-da").params(params).build();
    }

    @Test
    void sandboxWithoutUrlGetsAdvice() {
        assertThat(DaDeploymentCheck.advice("sandbox", DaDeploymentCheck.NOT_CONFIGURED))
                .contains("JIUWENBOX_URL").contains("OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=false");
        assertThat(DaDeploymentCheck.advice("sandbox", "local")).isEmpty();
        assertThat(DaDeploymentCheck.advice("sandbox", "sandbox")).isEmpty();
    }
}
