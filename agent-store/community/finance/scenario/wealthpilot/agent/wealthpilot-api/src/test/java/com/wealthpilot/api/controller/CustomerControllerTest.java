/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.mcp.McpClient;
import com.wealthpilot.mcp.transport.McpToolException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CustomerController 契约测试（对齐 Python backend/app/api/customers.py）：
 * list 直接透传 MCP data 段；summary——getCustomerFull empty → 404 {"detail":"客户不存在"}、
 * holdingValue 三级回落（BAL → current_value → purchase_amount，Python falsy 语义：0 也回落）
 * 且 round 2 位（half-even）、stats 内 camelCase 四键原样透传（命名策略不改 Map key）、
 * recommended = recommendations 回落 recommendedProducts、顶层键集与顺序逐字对齐。
 */
class CustomerControllerTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private McpClient mcpClient;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mcpClient = mock(McpClient.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new CustomerController(mcpClient))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    private Map<String, Object> body(MvcResult result) throws Exception {
        return SNAKE_MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
    }

    /**
     * Map 下转型：先断言再 {@link Class#cast}（无裸强转表达式）
     *
     * @param value value
     * @return result
     */
    private static Map<String, Object> statsOf(Object value) {
        assertThat(value).isInstanceOf(Map.class);
        Map<?, ?> raw = Map.class.cast(value);
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Number 下转型：先断言再 {@link Class#cast}（无裸强转表达式）
     *
     * @param value value
     * @return result
     */
    private static Number asNumber(Object value) {
        assertThat(value).isInstanceOf(Number.class);
        return Number.class.cast(value);
    }

    /**
     * kv 键值对列表（偶数个元素：k1, v1, k2, v2...）→ LinkedHashMap（保持插入序）
     *
     * @param kv kv
     * @return result
     */
    private static Map<String, Object> pairMap(List<Object> kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            m.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return m;
    }

    // ---------- GET /api/customers ----------

    @Test
    void list_passesThroughMcpResult() throws Exception {
        Map<String, Object> data = pairMap(List.of(
                "customers", List.of(pairMap(List.of("id", 1, "CUST_NAME", "客户A"))),
                "total", 1));
        when(mcpClient.listCustomers(null, 1, 50)).thenReturn(Mono.just(data));

        MvcResult result = mockMvc.perform(get("/api/customers")).andExpect(status().isOk()).andReturn();

        verify(mcpClient).listCustomers(null, 1, 50);
        Map<String, Object> body = body(result);

        // 透传：顶层键与内层键（CUST_NAME 大写原样）均不受命名策略影响
        assertThat(body.keySet()).containsExactly("customers", "total");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> customers = (List<Map<String, Object>>) body.get("customers");
        assertThat(customers.get(0).keySet()).containsExactly("id", "CUST_NAME");
        assertThat(customers.get(0).get("CUST_NAME")).isEqualTo("客户A");
    }

    @Test
    void list_forwardsQueryParams() throws Exception {
        when(mcpClient.listCustomers("客户", 2, 20)).thenReturn(Mono.just(pairMap(List.of("customers", List.of()))));

        mockMvc.perform(get("/api/customers").param("search", "客户").param("page", "2").param("pageSize", "20"))
                .andExpect(status().isOk());
        verify(mcpClient).listCustomers("客户", 2, 20);
    }
    @Test
    void list_mcpError_returns500() throws Exception {
        // Python list_customers 无错误兜底：MCP 失败 → 500（advice 兜底 "内部错误"）
        when(mcpClient.listCustomers(null, 1, 50))
                .thenReturn(Mono.error(new McpToolException("CUSTOMER_ERROR", "wealth_assistant_customer_list: 调用失败")));

        MvcResult result = mockMvc.perform(get("/api/customers"))
                .andExpect(status().isInternalServerError()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("内部错误");
    }

    // ---------- GET /api/customers/{id}/summary ----------

    @Test
    void summary_customerMissing_returns404() throws Exception {
        when(mcpClient.getCustomerFull(999)).thenReturn(Mono.empty());

        MvcResult result = mockMvc.perform(get("/api/customers/999/summary"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(result).get("detail")).isEqualTo("客户不存在");
    }

    @Test
    void summary_contractKeys_statsAndFallbacks() throws Exception {
        // held 四形态：BAL 直取 / 无 BAL 回落 current_value（字符串数字）/ 回落 purchase_amount /
        // BAL=0（Python falsy）继续回落 current_value
        List<Object> held = new ArrayList<>(List.of(
                pairMap(List.of("prd_nm", "A", "BAL", 100.5)),
                pairMap(List.of("prd_nm", "B", "current_value", "200")),
                pairMap(List.of("prd_nm", "C", "purchase_amount", 50)),
                pairMap(List.of("prd_nm", "D", "BAL", 0, "current_value", 3.456))));
        Map<String, Object> full = pairMap(List.of(
                "customer", pairMap(List.of("CUST_NAME", "客户A")),
                "assetInfo", pairMap(List.of("total_assets", 1000)),
                "activityInfo", pairMap(List.of()),
                "heldProducts", held,

                // recommendations 缺失 → 回落 recommendedProducts（Python or 链）
                "recommendedProducts", List.of(pairMap(List.of("prd_nm", "R1"))),
                "maturedProducts", List.of(pairMap(List.of("DUE_AMT", 1)), pairMap(List.of("DUE_AMT", 2)))));
        when(mcpClient.getCustomerFull(3)).thenReturn(Mono.just(full));

        MvcResult result = mockMvc.perform(get("/api/customers/3/summary"))
                .andExpect(status().isOk()).andReturn();

        Map<String, Object> body = body(result);

        // 顶层键集与顺序逐字对齐 Python customer_summary 返回字典
        assertThat(body.keySet()).containsExactly(
                "customer", "assetInfo", "activityInfo", "stats",
                "heldProducts", "recommendedProducts", "maturedProducts");

        Map<String, Object> stats = statsOf(body.get("stats"));

        // stats 内 camelCase 四键（契约例外，命名策略不改 Map key）
        assertThat(stats.keySet()).containsExactly("heldCount", "recommendedCount", "maturedCount", "holdingValue");
        assertThat(stats.get("heldCount")).isEqualTo(4);
        assertThat(stats.get("recommendedCount")).isEqualTo(1);
        assertThat(stats.get("maturedCount")).isEqualTo(2);

        // 100.5 + 200 + 50 + 3.456 = 353.956 → round 2 位 = 353.96
        assertThat(asNumber(stats.get("holdingValue")).doubleValue()).isEqualTo(353.96);

        // recommended 回落键内容 == recommendedProducts
        assertThat(body.get("recommendedProducts")).isEqualTo(List.of(pairMap(List.of("prd_nm", "R1"))));

        // heldProducts 透传原样（内层键 prd_nm/BAL/current_value/purchase_amount 不变）
        assertThat(body.get("heldProducts")).isEqualTo(held);

        // customer/assetInfo 透传
        assertThat(body.get("customer")).isEqualTo(pairMap(List.of("CUST_NAME", "客户A")));
        assertThat(body.get("assetInfo")).isEqualTo(pairMap(List.of("total_assets", 1000)));
    }

    @Test
    void summary_recommendationsPreferredOverFallback() throws Exception {
        Map<String, Object> full = pairMap(List.of(
                "customer", pairMap(List.of("CUST_NAME", "客户B")),
                "heldProducts", List.of(),
                "recommendations", List.of(pairMap(List.of("prd_nm", "REC", "score", 9))),
                "recommendedProducts", List.of(pairMap(List.of("prd_nm", "OLD"))),
                "maturedProducts", List.of()));
        when(mcpClient.getCustomerFull(4)).thenReturn(Mono.just(full));

        MvcResult result = mockMvc.perform(get("/api/customers/4/summary"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> body = body(result);

        // recommendations 非空 → 优先（含 score/priority 的 MCP 形态）
        assertThat(body.get("recommendedProducts")).isEqualTo(List.of(pairMap(List.of("prd_nm", "REC", "score", 9))));
    }

    @Test
    void summary_emptyRecommendations_fallsBack() throws Exception {
        Map<String, Object> full = pairMap(List.of(
                "recommendations", List.of(),          // 空列表（Python falsy）→ 回落
                "recommendedProducts", List.of(pairMap(List.of("prd_nm", "FB")))));
        when(mcpClient.getCustomerFull(5)).thenReturn(Mono.just(full));

        MvcResult result = mockMvc.perform(get("/api/customers/5/summary"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> body = body(result);
        assertThat(body.get("recommendedProducts")).isEqualTo(List.of(pairMap(List.of("prd_nm", "FB"))));

        // 缺失键（customer/heldProducts 等）→ 空容器兜底，stats 计数为 0
        assertThat(body.get("customer")).isEqualTo(Map.of());
        assertThat(body.get("heldProducts")).isEqualTo(List.of());
        Map<String, Object> stats = statsOf(body.get("stats"));
        assertThat(stats.get("heldCount")).isEqualTo(0);
        assertThat(stats.get("recommendedCount")).isEqualTo(1);
        assertThat(asNumber(stats.get("holdingValue")).doubleValue()).isEqualTo(0.0);
    }

    @Test
    void summary_holdingValue_roundsHalfEven() throws Exception {
        // 0.125 二进制可精确表示 → Python round(0.125, 2) = 0.12（银行家舍入）
        Map<String, Object> full = pairMap(List.of("heldProducts", List.of(pairMap(List.of("BAL", 0.125)))));
        when(mcpClient.getCustomerFull(6)).thenReturn(Mono.just(full));

        MvcResult result = mockMvc.perform(get("/api/customers/6/summary"))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> stats = statsOf(body(result).get("stats"));
        assertThat(asNumber(stats.get("holdingValue")).doubleValue()).isEqualTo(0.12);
    }
}
