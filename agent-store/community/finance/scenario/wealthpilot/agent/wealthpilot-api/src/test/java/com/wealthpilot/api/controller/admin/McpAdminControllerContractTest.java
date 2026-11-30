/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.store.McpServerAdminStore;
import com.wealthpilot.mcp.transport.McpToolCaller;
import com.wealthpilot.mcp.transport.McpToolInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * McpAdminController 契约测试：{servers:[...]} 包装形状与精确键集、api_token 打码/三态透传、
 * 400/404/409、test 端点（McpToolCaller.listTools mock：成功 {ok,tools[{name,description}]}、
 * description null 回落 ""、失败折叠 {ok:false,tools:[],error}、Bearer token 透传）、
 * reloadMcps 触发验证。
 */
class McpAdminControllerContractTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private McpServerAdminStore store;
    private McpToolCaller toolCaller;
    private AgentRuntime runtime;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        store = mock(McpServerAdminStore.class);
        toolCaller = mock(McpToolCaller.class);
        runtime = mock(AgentRuntime.class);
        McpAdminController controller = new McpAdminController(store, toolCaller, runtime);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    private McpServer server(int id, String name, String url, boolean enabled, String apiToken) {
        McpServer server = new McpServer();
        server.setId(id);
        server.setName(name);
        server.setUrl(url);
        server.setEnabled(enabled);
        server.setApiToken(apiToken);
        server.setCreatedAt("2026-09-01T00:00:00Z");
        server.setUpdatedAt("2026-09-02T00:00:00Z");
        return server;
    }

    private Map<String, Object> body(MvcResult result) throws Exception {
        return SNAKE_MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
    }

    private String json(Object value) throws Exception {
        return SNAKE_MAPPER.writeValueAsString(value);
    }

    // ---------- GET list ----------

    @Test
    void list_wrapsServersAndMasksTokens() throws Exception {
        when(store.listMcpServers()).thenReturn(List.of(
                server(1, "客户数据", "http://localhost:3101/mcp", true, "tok-abcdef"),
                server(2, "产品数据", "http://localhost:3102/mcp", false, "")));

        MvcResult result = mockMvc.perform(get("/api/admin/mcp")).andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("servers");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> servers = (List<Map<String, Object>>) body.get("servers");
        assertThat(servers).hasSize(2);

        Map<String, Object> first = servers.get(0);
        assertThat(first.keySet()).containsExactly(
                "id", "name", "url", "enabled", "api_token_set", "api_token", "created_at", "updated_at");
        assertThat(first.get("id")).isEqualTo(1);
        assertThat(first.get("url")).isEqualTo("http://localhost:3101/mcp");
        assertThat(first.get("enabled")).isEqualTo(true);
        assertThat(first.get("api_token_set")).isEqualTo(true);
        assertThat(first.get("api_token")).isEqualTo("********");

        Map<String, Object> second = servers.get(1);
        assertThat(second.get("enabled")).isEqualTo(false);
        assertThat(second.get("api_token_set")).isEqualTo(false);
        assertThat(second.get("api_token")).isEqualTo("");

        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("tok-abcdef");
    }

    // ---------- POST create ----------

    @Test
    void create_success_stripsValuesAndReloads() throws Exception {
        when(store.addMcpServer(anyString(), anyString(), anyBoolean(), anyString()))
                .thenReturn(server(3, "s1", "http://x/mcp", true, "abc"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "  s1  ");
        payload.put("url", "  http://x/mcp  ");
        payload.put("enabled", true);
        payload.put("api_token", "abc");

        MvcResult result = mockMvc.perform(post("/api/admin/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        verify(store).addMcpServer("s1", "http://x/mcp", true, "abc");
        verify(runtime).reloadMcps();
        Map<String, Object> body = body(result);
        assertThat(body.get("id")).isEqualTo(3);
        assertThat(body.get("api_token")).isEqualTo("***"); // len 3 → 3 星
        assertThat(body.get("api_token_set")).isEqualTo(true);
    }

    @Test
    void create_appliesDefaults() throws Exception {
        when(store.addMcpServer(anyString(), anyString(), anyBoolean(), anyString()))
                .thenReturn(server(4, "n", "u", true, ""));

        mockMvc.perform(post("/api/admin/mcp").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "n", "url", "u"))))
                .andExpect(status().isOk());

        // Python McpServerIn 默认：enabled=True / api_token or ""
        verify(store).addMcpServer("n", "u", true, "");
    }

    @Test
    void create_missingRequired_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("name", "n"))))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("name 和 url 必填");
        verify(store, never()).addMcpServer(anyString(), anyString(), anyBoolean(), anyString());
        verify(runtime, never()).reloadMcps();
    }

    @Test
    void create_uniqueName_returns409() throws Exception {
        when(store.addMcpServer(anyString(), anyString(), anyBoolean(), anyString()))
                .thenThrow(new DataIntegrityViolationException("UNIQUE constraint failed: mcp_servers.name"));

        MvcResult result = mockMvc.perform(post("/api/admin/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "dup", "url", "u"))))
                .andExpect(status().isConflict()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("名称已存在");
        verify(runtime, never()).reloadMcps();
    }

    // ---------- PUT ----------

    @Test
    void put_singleKeyPartialUpdate() throws Exception {
        when(store.getMcpServer(1)).thenReturn(server(1, "s1", "http://x/mcp", true, "tok"));
        when(store.updateServer(eq(1), any())).thenReturn(Optional.of(server(1, "s1", "http://x/mcp", false, "tok")));

        MvcResult result = mockMvc.perform(put("/api/admin/mcp/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk()).andReturn();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(store).updateServer(eq(1), captor.capture());
        assertThat(captor.getValue()).containsExactly(Map.entry("enabled", false));
        verify(runtime).reloadMcps();
        assertThat(body(result).get("enabled")).isEqualTo(false);
    }

    @Test
    void put_apiTokenTriStateAndStrip() throws Exception {
        when(store.getMcpServer(1)).thenReturn(server(1, "s1", "http://x/mcp", true, ""));
        when(store.updateServer(eq(1), any())).thenReturn(Optional.of(server(1, "n2", "http://y/mcp", true, "")));

        mockMvc.perform(put("/api/admin/mcp/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" n2 \",\"api_token\":\"new\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/admin/mcp/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"api_token\":\"\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/admin/mcp/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://y/mcp\"}"))
                .andExpect(status().isOk());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(store, times(3)).updateServer(eq(1), captor.capture());
        List<Map<String, Object>> patches = captor.getAllValues();
        assertThat(patches.get(0)).containsEntry("name", "n2").containsEntry("api_token", "new");
        assertThat(patches.get(1)).containsEntry("api_token", "");
        assertThat(patches.get(2)).doesNotContainKey("api_token").containsEntry("url", "http://y/mcp");
    }

    @Test
    void put_missingServer_returns404() throws Exception {
        when(store.getMcpServer(99)).thenReturn(null);

        MvcResult result = mockMvc.perform(put("/api/admin/mcp/99")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("MCP 服务不存在");
        verify(store, never()).updateServer(anyInt(), any(Map.class));
        verify(runtime, never()).reloadMcps();
    }

    @Test
    void put_storeIllegalArgument_returns400() throws Exception {
        when(store.getMcpServer(1)).thenReturn(server(1, "s1", "u", true, ""));
        when(store.updateServer(eq(1), any())).thenThrow(new IllegalArgumentException("字段类型不合法：enabled"));

        MvcResult result = mockMvc.perform(put("/api/admin/mcp/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":\"yes\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("字段类型不合法：enabled");
        verify(runtime, never()).reloadMcps();
    }

    // ---------- DELETE ----------

    @Test
    void delete_success_returnsOkAndReloads() throws Exception {
        when(store.deleteMcpServer(1)).thenReturn(true);

        MvcResult result = mockMvc.perform(delete("/api/admin/mcp/1"))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(result)).containsExactly(Map.entry("ok", true));
        verify(runtime).reloadMcps();
    }

    @Test
    void delete_missing_returns404() throws Exception {
        when(store.deleteMcpServer(99)).thenReturn(false);

        MvcResult result = mockMvc.perform(delete("/api/admin/mcp/99"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("MCP 服务不存在");
        verify(runtime, never()).reloadMcps();
    }

    // ---------- POST /{id}/test ----------

    @Test
    void test_success_listsToolsWithBearer() throws Exception {
        when(store.getMcpServer(1))
                .thenReturn(server(1, "s1", "http://localhost:3101/mcp", true, "secret-tok"));
        when(toolCaller.listTools("http://localhost:3101/mcp", "secret-tok")).thenReturn(Mono.just(List.of(
                new McpToolInfo("wealth_assistant_customer_list", "客户列表"),
                new McpToolInfo("t2", null))));

        MvcResult result = mockMvc.perform(post("/api/admin/mcp/1/test"))
                .andExpect(status().isOk()).andReturn();

        verify(toolCaller).listTools("http://localhost:3101/mcp", "secret-tok");
        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("ok", "tools");
        assertThat(body.get("ok")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
        assertThat(tools).hasSize(2);
        assertThat(tools.get(0).keySet()).containsExactly("name", "description");
        assertThat(tools.get(0).get("name")).isEqualTo("wealth_assistant_customer_list");
        assertThat(tools.get(0).get("description")).isEqualTo("客户列表");

        // Python: t.description or ""——null 回落空串
        assertThat(tools.get(1).get("description")).isEqualTo("");
    }

    @Test
    void test_failure_collapsesToErrorBody() throws Exception {
        when(store.getMcpServer(1)).thenReturn(server(1, "s1", "http://dead:9/mcp", true, ""));
        when(toolCaller.listTools("http://dead:9/mcp", ""))
                .thenReturn(Mono.error(new IllegalStateException("boom")));

        MvcResult result = mockMvc.perform(post("/api/admin/mcp/1/test"))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("ok", "tools", "error");
        assertThat(body.get("ok")).isEqualTo(false);
        assertThat(body.get("tools")).isEqualTo(List.of());

        // Python: f"{type(e).__name__}: {e}"
        assertThat(body.get("error")).isEqualTo("IllegalStateException: boom");
        verify(runtime, never()).reloadMcps();
    }

    @Test
    void test_missingServer_returns404() throws Exception {
        when(store.getMcpServer(99)).thenReturn(null);

        MvcResult result = mockMvc.perform(post("/api/admin/mcp/99/test"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("MCP 服务不存在");
    }
}
