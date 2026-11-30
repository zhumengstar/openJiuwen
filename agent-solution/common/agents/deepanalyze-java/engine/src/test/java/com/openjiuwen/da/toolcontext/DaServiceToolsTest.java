/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.da.testsupport.ToolResults;
import com.openjiuwen.harness.tools.ToolOutput;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DaServiceTools 单元测试：按描述文件以原名建工具、挂载名单、上下文头、平台错误体映射、
 * classpath 描述文件与 base_url 缺省不挂载、会话只选了一个知识库时补默认 kbId。
 *
 * @since 0.1.3
 */
class DaServiceToolsTest {
    private static final DaToolContext CONTEXT = new DaToolContext("session-7", "tenant-q", List.of("kb-9"));
    private static final String SPEC = """
            {"openapi":"3.1.0","info":{"title":"t","version":"1"},
             "paths":{
              "/v1/tools/echo":{"post":{"operationId":"echo","description":"echo tool",
                "parameters":[{"$ref":"#/components/parameters/XSessionId"}],
                "requestBody":{"content":{"application/json":{"schema":{"type":"object",
                  "properties":{"query":{"type":"string"}},"required":["query"]}}}},
                "responses":{"200":{"description":"ok"}}}},
              "/v1/tools/fail":{"post":{"operationId":"fail","description":"always 400",
                "responses":{"200":{"description":"ok"}}}},
              "/v1/tools/hidden":{"post":{"operationId":"hidden","description":"not included",
                "responses":{"200":{"description":"ok"}}}},
              "/v1/tools/soft":{"post":{"operationId":"soft","description":"200 with error body",
                "responses":{"200":{"description":"ok"}}}}},
             "components":{"parameters":{"XSessionId":{"name":"X-Session-Id","in":"header","required":true,
               "schema":{"type":"string"}}}}}
            """;

    private static final ToolCard WITH_KB = ToolCard.builder().id("wiki_browse").name("wiki_browse")
            .inputParams(Map.of("type", "object", "properties", Map.of("kbId", Map.of("type", "string")))).build();

    private static HttpServer server;
    private static int port;
    private static final Map<String, String> LAST_HEADERS = new ConcurrentHashMap<>();

    @TempDir
    Path tempDir;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tools/echo", exchange -> {
            LAST_HEADERS.clear();
            exchange.getRequestHeaders().forEach((k, v) -> LAST_HEADERS.put(k.toLowerCase(Locale.ROOT),
                    String.join(",", v)));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, "{\"echo\":" + body + "}");
        });
        server.createContext("/v1/tools/soft", exchange -> respond(exchange, 200,
                "{\"error\":true,\"message\":\"URL blocked\",\"suggestion\":\"try web_search\"}"));
        server.createContext("/v1/tools/fail", exchange -> respond(exchange, 400,
                "{\"error\":{\"code\":\"bad_request\",\"message\":\"kbId not in scope\",\"retryable\":false}}"));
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
    void load_includeList_onlyListedToolsWithOriginalNames() throws IOException {
        DaServiceTools tools = DaServiceTools.load(List.of(service(writeSpec(), "echo,fail")));

        assertThat(names(tools)).containsExactly("echo", "fail");
    }

    @Test
    void load_headerRefParams_notExposedToModel() throws Exception {
        Tool echo = toolNamed(DaServiceTools.load(List.of(service(writeSpec(), ""))), "echo");

        Map<String, Object> properties = ToolResults.map(echo.getCard().getInputParams().get("properties"));
        assertThat(List.copyOf(properties.keySet())).isEqualTo(List.of("query"));
    }

    @Test
    void invoke_success_parsedDataAndContextHeaders() throws Exception {
        Tool echo = toolNamed(DaServiceTools.load(List.of(service(writeSpec(), "echo"))), "echo");
        DaToolContextHolder.set(CONTEXT);

        ToolOutput output = ToolResults.output(echo.invoke(Map.of("query", "q1"), Map.of()));

        assertThat(output.isSuccess()).isTrue();
        assertThat(output.getData()).isEqualTo(Map.of("echo", Map.of("query", "q1")));
        assertThat(LAST_HEADERS).containsEntry("x-session-id", "session-7")
                .containsEntry("x-tenant-id", "tenant-q").containsEntry("x-kb-scope", "kb-9");
    }

    @Test
    void invoke_platformErrorBody_failureWithCodeAndMessage() throws Exception {
        Tool fail = toolNamed(DaServiceTools.load(List.of(service(writeSpec(), "fail"))), "fail");

        ToolOutput output = ToolResults.output(fail.invoke(Map.of(), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).isEqualTo("bad_request: kbId not in scope");
    }

    @Test
    void invoke_okStatusWithErrorBody_failureWithUnwrappedMessage() throws Exception {
        Tool soft = toolNamed(DaServiceTools.load(List.of(service(writeSpec(), "soft"))), "soft");

        ToolOutput output = ToolResults.output(soft.invoke(Map.of(), Map.of()));

        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).startsWith("URL blocked").contains("try web_search")
                .doesNotContain("\"error\":true");
    }

    @Test
    void parseOrRaw_jsonObjectEncodedAsString_unwrappedOnce() {
        assertThat(DaServiceTools.ServiceTool.parseOrRaw("\"{\\\"success\\\":true,\\\"id\\\":\\\"m1\\\"}\""))
                .isEqualTo(Map.of("success", true, "id", "m1"));
        assertThat(DaServiceTools.ServiceTool.parseOrRaw("\"Wayback snapshot {not json\""))
                .isEqualTo("Wayback snapshot {not json");
        assertThat(DaServiceTools.ServiceTool.parseOrRaw("\"{broken\"")).isEqualTo("{broken");
    }

    @Test
    void errorMessage_stringErrorUnwrapped_otherFieldsKept() {
        assertThat(DaServiceTools.ServiceTool.errorMessage(Map.of("error", "查询失败: column x"),
                "{\"error\":\"查询失败: column x\"}")).isEqualTo("查询失败: column x");
        assertThat(DaServiceTools.ServiceTool.errorMessage(Map.of("success", false), "raw"))
                .isEqualTo("raw");
    }

    @Test
    void load_blankBaseUrl_notMounted() throws IOException {
        McpServerConfig config = service(writeSpec(), "");
        config.getParams().put(DaServiceTools.PARAM_BASE_URL, " ");

        assertThat(names(DaServiceTools.load(List.of(config)))).isEmpty();
    }

    @Test
    void load_sameToolInTwoServices_earlierServiceWins() throws IOException {
        McpServerConfig first = service(writeSpec(), "echo");
        McpServerConfig second = service(writeSpec(), "echo,fail");
        second.setServerName("second");

        DaServiceTools tools = DaServiceTools.load(List.of(first, second));

        assertThat(names(tools)).containsExactly("echo", "fail");
    }

    @Test
    void load_bundledKnowledgeSpec_reprocessDocumentOnly() {
        McpServerConfig config = service("classpath:tools/openapi/knowledge-service.engine.json", "");

        assertThat(names(DaServiceTools.load(List.of(config)))).containsExactly("reprocess_document");
    }

    @Test
    void load_bundledEngineSpec_toolPlatformToolsWithoutJavaOwnedNames() {
        McpServerConfig config = service("classpath:tools/openapi/tool-platform.engine.json", "");

        List<String> names = names(DaServiceTools.load(List.of(config)));

        assertThat(names).contains("kb_search", "wiki_browse", "run_sql", "cron_list")
                .doesNotContain("think", "finish", "sleep", "structured_output", "push_file", "context_expand");

        // reprocess_document 只由知识服务提供，工具组服务的描述文件里不再有它
        assertThat(names).hasSize(20).doesNotContain("reprocess_document", "agent_memory");
    }

    // 没配地址时不挂载，告警里列出少了哪些工具
    @Test
    void load_blankBaseUrl_notMountedAndMissingToolsListed() {
        McpServerConfig config = McpServerConfig.builder().serverId("tool-platform").serverName("tool-platform")
                .serverPath("classpath:tools/openapi/tool-platform.engine.json").clientType("openapi-da")
                .params(new HashMap<>(Map.of(DaServiceTools.PARAM_BASE_URL, " "))).build();

        assertThat(names(DaServiceTools.load(List.of(config)))).isEmpty();
        assertThat(DaServiceTools.declaredToolNames(config)).hasSize(20).contains("kb_search", "cron_create");
    }

    @Test
    void declaredToolNames_followsIncludeList() throws IOException {
        assertThat(DaServiceTools.declaredToolNames(service(writeSpec(), "echo,soft")))
                .containsExactly("echo", "soft");
        assertThat(DaServiceTools.declaredToolNames(service(tempDir.resolve("absent.json"), ""))).isEmpty();
    }

    // 地址为空、也没配描述文件时只是告警里列不出工具名，启动不能因此失败
    @Test
    void load_blankBaseUrlWithoutSpec_notMountedAndNoFailure() {
        McpServerConfig config = McpServerConfig.builder().serverId("svc").serverName("svc").serverPath(null)
                .clientType("openapi-da").params(new HashMap<>(Map.of(DaServiceTools.PARAM_BASE_URL, ""))).build();

        assertThat(DaServiceTools.declaredToolNames(config)).isEmpty();
        assertThat(names(DaServiceTools.load(List.of(config)))).isEmpty();
    }

    // 会话只选了一个知识库时补默认 kbId（缺 kbId 时模型会编造 ID）
    @Test
    void singleKbScope_missingKbId_filled() {
        Map<String, Object> args = DaServiceTools.withDefaultKbId(WITH_KB, Map.of("listDocuments", true),
                Optional.of(new DaToolContext("s1", "t", List.of("kb-1"))));
        assertThat(args).containsEntry("kbId", "kb-1").containsEntry("listDocuments", true);
    }

    @Test
    void explicitKbId_orSeveralKbs_orNoKbParam_leftAlone() {
        Optional<DaToolContext> one = Optional.of(new DaToolContext("s1", "t", List.of("kb-1")));
        Optional<DaToolContext> two = Optional.of(new DaToolContext("s1", "t", List.of("kb-1", "kb-2")));
        ToolCard noKb = ToolCard.builder().id("web_search").name("web_search")
                .inputParams(Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string"))))
                .build();
        assertThat(DaServiceTools.withDefaultKbId(WITH_KB, Map.of("kbId", "kb-9"), one)).containsEntry("kbId", "kb-9");
        assertThat(DaServiceTools.withDefaultKbId(WITH_KB, Map.of(), two)).doesNotContainKey("kbId");
        assertThat(DaServiceTools.withDefaultKbId(noKb, Map.of("query", "x"), one)).doesNotContainKey("kbId");
        assertThat(DaServiceTools.withDefaultKbId(WITH_KB, Map.of(), Optional.empty())).doesNotContainKey("kbId");
    }

    private Path writeSpec() throws IOException {
        Path spec = tempDir.resolve("spec.json");
        Files.writeString(spec, SPEC, StandardCharsets.UTF_8);
        return spec;
    }

    private static McpServerConfig service(Object specPath, String include) {
        Map<String, Object> params = new HashMap<>();
        params.put(DaServiceTools.PARAM_BASE_URL, "http://127.0.0.1:" + port);
        params.put(DaServiceTools.PARAM_INCLUDE_TOOLS, include);
        return McpServerConfig.builder().serverId("svc").serverName("svc").serverPath(String.valueOf(specPath))
                .clientType("openapi-da").params(params).build();
    }

    private static Tool toolNamed(DaServiceTools tools, String name) {
        return tools.tools.stream().filter(t -> name.equals(t.getCard().getName())).findFirst().orElseThrow();
    }

    private static List<String> names(DaServiceTools tools) {
        return tools.tools.stream().map(tool -> tool.getCard().getName()).toList();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }
}
