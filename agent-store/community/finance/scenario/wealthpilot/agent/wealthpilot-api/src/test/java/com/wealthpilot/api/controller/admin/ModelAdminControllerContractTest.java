/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.agent.ping.ModelPingService;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.store.ModelAdminStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ModelAdminController 契约测试（MockMvc standalone + SNAKE_CASE mapper + GlobalExceptionHandler，
 * 复刻 SessionControllerChatContractTest 装配模式）：
 * 精确断言 JSON 键与包装形状（{models:[...]}）、token 永不明文（打码 + token_set）、
 * role_label 映射、部分更新单键、token 三态透传、400/404/409、test 端点 ping mock 与 thinking 开关、
 * reloadModel 触发验证。
 */
class ModelAdminControllerContractTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private ModelAdminStore store;
    private ModelPingService pingService;
    private AgentRuntime runtime;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        store = mock(ModelAdminStore.class);
        pingService = mock(ModelPingService.class);
        runtime = mock(AgentRuntime.class);
        ModelAdminController controller = new ModelAdminController(store, pingService, runtime);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    // ---------- fixtures ----------

    private ModelConfig model(int id, String name, String role, String token) {
        ModelConfig config = new ModelConfig();
        config.setId(id);
        config.setName(name);
        config.setBaseUrl("https://gw.example.com/v3");
        config.setModel("glm-5.3");
        config.setToken(token);
        config.setRole(role);
        config.setThinkingBudget(2048);
        config.setMaxTokens(4096);
        config.setEnabled(true);
        config.setCreatedAt("2026-09-01T00:00:00Z");
        config.setUpdatedAt("2026-09-02T00:00:00Z");
        return config;
    }

    private Map<String, Object> body(MvcResult result) throws Exception {
        return SNAKE_MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
    }

    private String json(Object value) throws Exception {
        return SNAKE_MAPPER.writeValueAsString(value);
    }

    // ---------- GET list ----------

    @Test
    void list_wrapsModelsAndMasksTokens() throws Exception {
        when(store.listModels()).thenReturn(List.of(
                model(1, "主模型", "main", "__YOUR_API_KEY__"),
                model(2, "备用", "standby", "")));

        MvcResult result = mockMvc.perform(get("/api/admin/model")).andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        assertThat(body.keySet()).containsExactly("models");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) body.get("models");
        assertThat(models).hasSize(2);

        Map<String, Object> first = models.get(0);
        assertThat(first.keySet()).containsExactly(
                "id", "name", "base_url", "model", "role", "role_label",
                "thinking_budget", "max_tokens", "enabled", "token_set", "token",
                "created_at", "updated_at");
        assertThat(first.get("id")).isEqualTo(1);
        assertThat(first.get("base_url")).isEqualTo("https://gw.example.com/v3");
        assertThat(first.get("role_label")).isEqualTo("主对话");
        assertThat(first.get("thinking_budget")).isEqualTo(2048);
        assertThat(first.get("max_tokens")).isEqualTo(4096);
        assertThat(first.get("enabled")).isEqualTo(true);
        assertThat(first.get("token_set")).isEqualTo(true);

        // token 打码 "*" × min(len,8)，明文永不出现在响应里
        assertThat(first.get("token")).isEqualTo("********");

        Map<String, Object> second = models.get(1);
        assertThat(second.get("role_label")).isEqualTo("备用");
        assertThat(second.get("token_set")).isEqualTo(false);
        assertThat(second.get("token")).isEqualTo("");

        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("__YOUR_API_KEY__");
    }

    @Test
    void list_roleLabel_impressionAndUnknownRoleFallback() throws Exception {
        // Python admin_model.py:16 ROLE_LABELS = {"main":"主对话","impression":"初印象","standby":"备用"}
        // 值级锁定 impression→初印象（三元组之一），及 :31 .get(role, role) 未知角色原样回退
        when(store.listModels()).thenReturn(List.of(
                model(1, "初印象模型", "impression", ""),
                model(2, "未来角色", "future_new", "")));

        MvcResult result = mockMvc.perform(get("/api/admin/model")).andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) body.get("models");
        assertThat(models).hasSize(2);

        // impression 命中 ROLE_LABELS → 中文文案（若表被改/漏回退成英文 "impression" 即回归）
        assertThat(models.get(0).get("role")).isEqualTo("impression");
        assertThat(models.get(0).get("role_label")).isEqualTo("初印象");

        // 未知 role 不在 ROLE_LABELS → 原样回退 role 本身（.getOrDefault(role, role)）
        assertThat(models.get(1).get("role")).isEqualTo("future_new");
        assertThat(models.get(1).get("role_label")).isEqualTo("future_new");
    }

    // ---------- POST create ----------

    @Test
    void create_success_stripsValuesAndReloads() throws Exception {
        when(store.addModel(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt(), anyInt(), anyBoolean())).thenReturn(model(3, "m1", "main", "tok123456789"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "  m1  ");
        payload.put("base_url", "  https://gw  ");
        payload.put("model", "  glm-5.3  ");
        payload.put("role", "main");
        payload.put("token", "tok123456789");
        payload.put("thinking_budget", 2048);
        payload.put("max_tokens", 4096);
        payload.put("enabled", true);

        MvcResult result = mockMvc.perform(post("/api/admin/model")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        verify(store).addModel("m1", "https://gw", "glm-5.3", "tok123456789", "main", 2048, 4096, true);
        verify(runtime).reloadModel();
        Map<String, Object> body = body(result);
        assertThat(body.get("id")).isEqualTo(3);
        assertThat(body.get("name")).isEqualTo("m1");
        assertThat(body.get("token")).isEqualTo("********"); // len 12 → 8 星
        assertThat(body.get("token_set")).isEqualTo(true);
    }

    @Test
    void create_appliesDefaults() throws Exception {
        when(store.addModel(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt(), anyInt(), anyBoolean())).thenReturn(model(4, "n", "standby", ""));

        mockMvc.perform(post("/api/admin/model")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "n", "base_url", "u", "model", "m"))))
                .andExpect(status().isOk());

        // Python ModelIn 默认：token "" / role standby / thinking_budget 1024 / max_tokens 8192 / enabled True
        verify(store).addModel("n", "u", "m", "", "standby", 1024, 8192, true);
    }

    @Test
    void create_missingRequired_returns400() throws Exception {
        for (String content : List.of(
                json(Map.of("name", "n")),
                json(Map.of("name", "   ", "base_url", "u", "model", "m")),
                json(Map.of("name", "n", "base_url", "u", "model", "")))) {
            MvcResult result = mockMvc.perform(post("/api/admin/model")
                            .contentType(MediaType.APPLICATION_JSON).content(content))
                    .andExpect(status().isBadRequest()).andReturn();
            assertThat(body(result).get("detail")).isEqualTo("name、base_url、model 必填");
        }
        verify(store, never()).addModel(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyInt(), anyInt(), anyBoolean());
        verify(runtime, never()).reloadModel();
    }

    @Test
    void create_invalidRole_returns400() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "n");
        payload.put("base_url", "u");
        payload.put("model", "m");
        payload.put("role", "boss");

        MvcResult result = mockMvc.perform(post("/api/admin/model")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("role 必须是 main/impression/standby");
        verify(store, never()).addModel(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void create_badFieldType_returns400() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "n");
        payload.put("base_url", "u");
        payload.put("model", "m");
        payload.put("thinking_budget", "abc");

        MvcResult result = mockMvc.perform(post("/api/admin/model")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("字段类型不合法：thinking_budget");
    }

    @Test
    void create_uniqueName_returns409() throws Exception {
        when(store.addModel(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt(), anyInt(), anyBoolean()))
                .thenThrow(new DataIntegrityViolationException("UNIQUE constraint failed: models.name"));

        MvcResult result = mockMvc.perform(post("/api/admin/model")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "dup", "base_url", "u", "model", "m"))))
                .andExpect(status().isConflict()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("名称已存在");
        verify(runtime, never()).reloadModel();
    }

    // ---------- PUT partial update ----------

    @Test
    void put_singleKeyPartialUpdate() throws Exception {
        ModelConfig existing = model(1, "m1", "main", "tok");
        when(store.getModel(1)).thenReturn(existing);
        ModelConfig updated = model(1, "m1", "main", "tok");
        updated.setEnabled(false);
        when(store.updateModel(eq(1), any())).thenReturn(Optional.of(updated));

        MvcResult result = mockMvc.perform(put("/api/admin/model/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk()).andReturn();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(store).updateModel(eq(1), captor.capture());

        // 部分更新：仅 enabled 一个键进 patch（模拟 FastAPI exclude_unset）
        assertThat(captor.getValue()).containsExactly(Map.entry("enabled", false));
        verify(runtime).reloadModel();
        assertThat(body(result).get("enabled")).isEqualTo(false);
    }

    @Test
    void put_tokenTriStateAndStrip() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "old"));
        when(store.updateModel(eq(1), any())).thenReturn(Optional.of(model(1, "n2", "main", "")));

        // ①有值更新 + name strip
        mockMvc.perform(put("/api/admin/model/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" n2 \",\"token\":\"new-token\"}"))
                .andExpect(status().isOk());

        // ②""=清除
        mockMvc.perform(put("/api/admin/model/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"\"}"))
                .andExpect(status().isOk());

        // ③缺省=不改（patch 无 token 键）
        mockMvc.perform(put("/api/admin/model/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"max_tokens\":1000}"))
                .andExpect(status().isOk());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(store, org.mockito.Mockito.times(3)).updateModel(eq(1), captor.capture());
        List<Map<String, Object>> patches = captor.getAllValues();
        assertThat(patches.get(0)).containsEntry("name", "n2").containsEntry("token", "new-token");
        assertThat(patches.get(1)).containsEntry("token", "");
        assertThat(patches.get(2)).doesNotContainKey("token").containsEntry("max_tokens", 1000);
    }

    @Test
    void put_missingModel_returns404() throws Exception {
        when(store.getModel(99)).thenReturn(null);

        MvcResult result = mockMvc.perform(put("/api/admin/model/99")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("模型不存在");
        verify(store, never()).updateModel(anyInt(), any(Map.class));
        verify(runtime, never()).reloadModel();
    }

    @Test
    void put_invalidRole_returns400() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "tok"));

        MvcResult result = mockMvc.perform(put("/api/admin/model/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"boss\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("role 必须是 main/impression/standby");
        verify(store, never()).updateModel(anyInt(), any(Map.class));
    }

    @Test
    void put_storeIllegalArgument_returns400() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "tok"));
        when(store.updateModel(eq(1), any())).thenThrow(new IllegalArgumentException("字段类型不合法：max_tokens"));

        MvcResult result = mockMvc.perform(put("/api/admin/model/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"max_tokens\":\"abc\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("字段类型不合法：max_tokens");
        verify(runtime, never()).reloadModel();
    }

    @Test
    void put_uniqueName_returns409() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "tok"));
        when(store.updateModel(eq(1), any()))
                .thenThrow(new DataIntegrityViolationException("UNIQUE constraint failed: models.name"));

        mockMvc.perform(put("/api/admin/model/1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"dup\"}"))
                .andExpect(status().isConflict());
        verify(runtime, never()).reloadModel();
    }

    // ---------- DELETE ----------

    @Test
    void delete_success_returnsOkAndReloads() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "tok"));
        when(store.deleteModel(1)).thenReturn(true);

        MvcResult result = mockMvc.perform(delete("/api/admin/model/1"))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(result)).containsExactly(Map.entry("ok", true));
        verify(runtime).reloadModel();
    }

    @Test
    void delete_missing_returns404() throws Exception {
        when(store.getModel(99)).thenReturn(null);

        MvcResult result = mockMvc.perform(delete("/api/admin/model/99"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("模型不存在");
        verify(runtime, never()).reloadModel();
    }

    @Test
    void delete_raceLost_returns404() throws Exception {
        when(store.getModel(1)).thenReturn(model(1, "m1", "main", "tok"));
        when(store.deleteModel(1)).thenReturn(false);

        mockMvc.perform(delete("/api/admin/model/1")).andExpect(status().isNotFound());
        verify(runtime, never()).reloadModel();
    }

    // ---------- POST /{id}/test ----------

    @Test
    void testRow_mainRole_pingsWithThinking() throws Exception {
        ModelConfig row = model(1, "m1", "main", "tok");
        when(store.getModel(1)).thenReturn(row);
        when(pingService.ping(row.getBaseUrl(), "tok", "glm-5.3", row.getThinkingBudget(), true))
                .thenReturn(new ModelPingService.PingResult(true, 1234L, "pong", null));

        MvcResult result = mockMvc.perform(post("/api/admin/model/1/test"))
                .andExpect(status().isOk()).andReturn();

        // 回归（发现3）：budget 用行自身 thinking_budget=2048（≠全局 yml 1024），
        // 对齐 Python test_model → _ping(..., row["thinking_budget"], ...)
        verify(pingService).ping(row.getBaseUrl(), "tok", "glm-5.3", 2048, true);
        Map<String, Object> body = body(result);

        // Python: {**result, "model": row["model"]}——成功体键序 ok/latency_ms/preview/model
        assertThat(body.keySet()).containsExactly("ok", "latency_ms", "preview", "model");
        assertThat(body.get("ok")).isEqualTo(true);
        assertThat(body.get("latency_ms")).isEqualTo(1234);
        assertThat(body.get("preview")).isEqualTo("pong");
        assertThat(body.get("model")).isEqualTo("glm-5.3");
    }

    @Test
    void testRow_impressionRole_disablesThinking() throws Exception {
        ModelConfig row = model(2, "imp", "impression", "tok");
        when(store.getModel(2)).thenReturn(row);
        when(pingService.ping(anyString(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new ModelPingService.PingResult(true, 5L, "p", null));

        mockMvc.perform(post("/api/admin/model/2/test")).andExpect(status().isOk());
        verify(pingService).ping(row.getBaseUrl(), "tok", "glm-5.3", row.getThinkingBudget(), false);
    }

    @Test
    void testRow_failure_omitsNullKeys() throws Exception {
        ModelConfig row = model(1, "m1", "main", "tok");
        when(store.getModel(1)).thenReturn(row);
        when(pingService.ping(anyString(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new ModelPingService.PingResult(false, null, null, "SocketTimeoutException: timeout"));

        MvcResult result = mockMvc.perform(post("/api/admin/model/1/test"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> body = body(result);

        // 失败体只含 ok/error/model（Python 省略 null 键，不带 latency_ms/preview）
        assertThat(body.keySet()).containsExactly("ok", "error", "model");
        assertThat(body.get("ok")).isEqualTo(false);
        assertThat(body.get("error")).isEqualTo("SocketTimeoutException: timeout");
    }

    @Test
    void testRow_missing_returns404() throws Exception {
        when(store.getModel(99)).thenReturn(null);

        MvcResult result = mockMvc.perform(post("/api/admin/model/99/test"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("模型不存在");
    }

    // ---------- POST /test (draft) ----------

    @Test
    void testDraft_blankTokenWithModelId_fallsBackToStoredToken() throws Exception {
        when(store.getModel(7)).thenReturn(model(7, "saved", "main", "stored-token"));
        when(pingService.ping(anyString(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new ModelPingService.PingResult(true, 10L, "ok", null));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base_url", "https://gw");
        payload.put("model", "glm");
        payload.put("token", "");
        payload.put("model_id", 7);

        MvcResult result = mockMvc.perform(post("/api/admin/model/test")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk()).andReturn();

        verify(pingService).ping("https://gw", "stored-token", "glm", null, true);

        // 草稿测试响应不带 model 键（Python test_draft 直接 return result）
        assertThat(body(result).keySet()).containsExactly("ok", "latency_ms", "preview");
    }

    @Test
    void testDraft_explicitToken_skipsLookup() throws Exception {
        when(pingService.ping(anyString(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new ModelPingService.PingResult(true, 10L, "ok", null));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base_url", "u");
        payload.put("model", "m");
        payload.put("token", "t");
        payload.put("model_id", 7);
        payload.put("role", "impression");

        mockMvc.perform(post("/api/admin/model/test")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk());

        verify(pingService).ping("u", "t", "m", null, false); // impression → thinking=false
        verify(store, never()).getModel(anyInt());
    }

    @Test
    void testDraft_withThinkingBudget_passesDraftBudgetToPing() throws Exception {
        // 回归（发现3）：Python test_draft → _ping(..., payload.thinking_budget, ...)，
        // 草稿编辑中的 budget 必须原样传入 ping（而非全局 yml 值）
        when(pingService.ping(anyString(), anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new ModelPingService.PingResult(true, 10L, "ok", null));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base_url", "u");
        payload.put("model", "m");
        payload.put("token", "t");
        payload.put("thinking_budget", 4096);

        mockMvc.perform(post("/api/admin/model/test")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isOk());

        verify(pingService).ping("u", "t", "m", 4096, true);
    }

    @Test
    void testDraft_invalidThinkingBudget_returns400() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base_url", "u");
        payload.put("model", "m");
        payload.put("thinking_budget", "abc");

        MvcResult result = mockMvc.perform(post("/api/admin/model/test")
                        .contentType(MediaType.APPLICATION_JSON).content(json(payload)))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("字段类型不合法：thinking_budget");
    }

    @Test
    void testDraft_missingRequired_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/model/test")
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("model", "m"))))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("base_url、model 必填");
    }
}
