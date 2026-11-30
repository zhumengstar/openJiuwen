/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DaOpenApiClient 单元测试：静态头/动态上下文头/spec header 参数分流/请求体正确性。
 * 以 JDK 内置 HttpServer 捕获真实出站请求取证。
 *
 * @since 0.1.1
 */
class DaOpenApiClientTest {
    private static final DaToolContext CONTEXT =
            new DaToolContext("session-9", "tenant-z", List.of("kb-1", "kb-2"));

    private static com.sun.net.httpserver.HttpServer server;
    private static int port;
    private static final Map<String, String> LAST_HEADERS = new ConcurrentHashMap<>();
    private static volatile String lastBody = "";
    private static volatile String lastPath = "";

    @TempDir
    Path tempDir;

    private DaOpenApiClient client;

    @BeforeAll
    static void startServer() throws IOException {
        server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tools/echo", exchange -> {
            LAST_HEADERS.clear();
            exchange.getRequestHeaders().forEach((k, v) -> LAST_HEADERS.put(k, String.join(",", v)));
            lastPath = exchange.getRequestURI().toString();
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] payload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @AfterEach
    void tearDown() {
        DaToolContextHolder.clear();
    }

    @Test
    void callTool_contextPresent_fourDynamicHeadersSent() throws Exception {
        client = newClient(Map.of());
        DaToolContextHolder.set(CONTEXT);

        client.callTool("echo", Map.of("query", "q"), 5);

        assertThat(header(DaOpenApiClient.HEADER_SESSION_ID)).isEqualTo("session-9");
        assertThat(header(DaOpenApiClient.HEADER_TENANT_ID)).isEqualTo("tenant-z");
        assertThat(header(DaOpenApiClient.HEADER_KB_SCOPE)).isEqualTo("kb-1,kb-2");
        assertThat(header(DaOpenApiClient.HEADER_REQUEST_ID)).isNotBlank();
    }

    @Test
    void callTool_contextAbsent_noDynamicHeaders() throws Exception {
        client = newClient(Map.of());

        client.callTool("echo", Map.of("query", "q"), 5);

        assertThat(header(DaOpenApiClient.HEADER_SESSION_ID)).isNull();
        assertThat(header(DaOpenApiClient.HEADER_TENANT_ID)).isNull();
        assertThat(header(DaOpenApiClient.HEADER_KB_SCOPE)).isNull();
        assertThat(header(DaOpenApiClient.HEADER_REQUEST_ID)).isNull();
    }

    @Test
    void callTool_staticAuthHeaders_sent() throws Exception {
        client = newClient(Map.of("X-Api-Key", "static-secret"));

        client.callTool("echo", Map.of("query", "q"), 5);

        assertThat(header("X-Api-Key")).isEqualTo("static-secret");
    }

    @Test
    void callTool_specHeaderParam_routedToHeaderNotBody() throws Exception {
        client = newClient(Map.of());

        client.callTool("echo", Map.of("query", "q", "X-Trace-Tag", "tag-1"), 5);

        assertThat(header("X-Trace-Tag")).isEqualTo("tag-1");
        assertThat(lastBody).contains("\"query\":\"q\"").doesNotContain("X-Trace-Tag");
    }

    @Test
    void callTool_refHeaderParam_routedToHeader() throws Exception {
        client = newRefClient();

        client.callTool("echo_ref", Map.of("query", "q", "X-Ref-Tag", "ref-1"), 5);

        assertThat(header("X-Ref-Tag")).isEqualTo("ref-1");
        assertThat(lastBody).doesNotContain("X-Ref-Tag");
    }

    @Test
    void callTool_emptyKbScope_emptyHeaderSent() throws Exception {
        client = newClient(Map.of());
        DaToolContextHolder.set(new DaToolContext("session-9", "tenant-z", List.of()));

        client.callTool("echo", Map.of("query", "q"), 5);

        // 平台契约：头必须存在、允许为空（RFC-002）；空作用域发空值头而非不发
        assertThat(header(DaOpenApiClient.HEADER_KB_SCOPE)).isEqualTo("");
    }

    @Test
    void callTool_unknownTool_throws() throws Exception {
        client = newClient(Map.of());

        assertThatThrownBy(() -> client.callTool("missing", Map.of(), 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void listTools_parentRegistryAndIndexAligned() throws Exception {
        client = newClient(Map.of());

        assertThat(client.listTools(1)).hasSize(1);
        assertThat(client.getToolInfo("echo", 1)).isPresent();
    }

    private static String header(String name) {
        return LAST_HEADERS.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    private DaOpenApiClient newClient(Map<String, String> authHeaders) throws Exception {
        Path spec = tempDir.resolve("spec.json");
        Files.writeString(spec, specJson(), StandardCharsets.UTF_8);
        McpServerConfig config = new McpServerConfig();
        config.setServerName("test-server");
        config.setServerPath(spec.toString());
        config.setClientType("openapi-da");
        config.setAuthHeaders(authHeaders);
        DaOpenApiClient newClientInstance = new DaOpenApiClient(config);
        newClientInstance.connect(1, 5);
        return newClientInstance;
    }

    private DaOpenApiClient newRefClient() throws Exception {
        Path spec = tempDir.resolve("spec-ref.json");
        Files.writeString(spec, refSpecJson(), StandardCharsets.UTF_8);
        McpServerConfig config = new McpServerConfig();
        config.setServerName("test-server");
        config.setServerPath(spec.toString());
        config.setClientType("openapi-da");
        DaOpenApiClient newClientInstance = new DaOpenApiClient(config);
        newClientInstance.connect(1, 5);
        return newClientInstance;
    }

    private String refSpecJson() {
        return """
                {
                  "openapi": "3.0.0",
                  "info": {"title": "t", "version": "1"},
                  "servers": [{"url": "http://127.0.0.1:%d"}],
                  "components": {"parameters": {"RefTag": {
                    "name": "X-Ref-Tag", "in": "header", "required": false,
                    "schema": {"type": "string"}
                  }}},
                  "paths": {
                    "/v1/tools/echo": {
                      "post": {
                        "operationId": "echo_ref",
                        "parameters": [{"$ref": "#/components/parameters/RefTag"}],
                        "requestBody": {"content": {"application/json": {"schema": {
                          "type": "object",
                          "properties": {"query": {"type": "string"}},
                          "required": ["query"]
                        }}}},
                        "responses": {"200": {"description": "ok"}}
                      }
                    }
                  }
                }
                """.formatted(port);
    }

    private String specJson() {
        return """
                {
                  "openapi": "3.0.0",
                  "info": {"title": "t", "version": "1"},
                  "servers": [{"url": "http://127.0.0.1:%d"}],
                  "paths": {
                    "/v1/tools/echo": {
                      "post": {
                        "operationId": "echo",
                        "parameters": [
                          {"name": "X-Trace-Tag", "in": "header", "required": false,
                           "schema": {"type": "string"}}
                        ],
                        "requestBody": {"content": {"application/json": {"schema": {
                          "type": "object",
                          "properties": {"query": {"type": "string"}},
                          "required": ["query"]
                        }}}},
                        "responses": {"200": {"description": "ok"}}
                      }
                    }
                  }
                }
                """.formatted(port);
    }
}
